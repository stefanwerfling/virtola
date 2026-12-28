package app.virtola

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.Closeable
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * A machine's X server, run as an Android process next to the machine
 * instead of inside it: in proot, every system call of the X server stops it
 * for the tracer, and the X server makes thousands per second. It is
 * xorg-server's Xvfb built for Android (native/xserver, libxvfb.so), with
 * the same socket and framebuffer file the one inside the machine had, so
 * nothing else changes for clients or for DesktopActivity.
 *
 * Keyboard maps are compiled by the machine's xkbcomp, through a wrapper
 * that runs it in proot.
 *
 * The screen is a hardware buffer ([screen]) that DesktopGl samples
 * directly; if that is not possible, it is the framebuffer file as before.
 * When the screen grows or shrinks (monitors, see Monitors), the server
 * sends a new buffer, which replaces [screen].
 */
class XServer private constructor(
    private val process: Process,
    private val pid: Int?,
) : Closeable {
    @Volatile private var closing = false

    /** The server's screen; null if it is in the framebuffer file. */
    @Volatile var screen: HardwareScreen? = null
        private set

    /** Called (on a background thread) with each new [screen]. */
    val screenListeners = java.util.concurrent.CopyOnWriteArrayList<(HardwareScreen) -> Unit>()

    /** Where the server sends new screens, while it runs. */
    private var screenSocket: String? = null
    private var screenListener = -1

    val isAlive get() = process.isAlive

    override fun close() {
        closing = true
        stopScreens()
        process.destroy() // SIGTERM: Xvfb exits cleanly
        if (!process.waitFor(2, TimeUnit.SECONDS)) pid?.let { runCatching { Os.kill(it, OsConstants.SIGKILL) } }
    }

    /** Takes the new screens the server sends, until it ends. */
    private fun acceptScreens(id: String) {
        Thread {
            try {
                while (!closing && process.isAlive) {
                    val buffer = synchronized(this) {
                        if (screenListener < 0) null else HardwareScreen.accept(screenListener, 250)
                    } ?: continue
                    val screen = HardwareScreen(buffer)
                    this.screen = screen
                    Log.i(TAG, "$id: screen now ${screen.width}x${screen.height}")
                    screenListeners.forEach { runCatching { it(screen) }.onFailure { e -> Log.w(TAG, "Screen listener failed", e) } }
                }
            } finally {
                stopScreens()
            }
        }.apply { name = "x-screens-$id"; isDaemon = true }.start()
    }

    private fun stopScreens() = synchronized(this) {
        if (screenListener >= 0) {
            HardwareScreen.close(screenListener)
            screenListener = -1
            screenSocket?.let { File(it).delete() }
        }
    }

    companion object {
        private const val TAG = "VirtolaXServer"
        private const val START_TIMEOUT_MS = 5000L

        /** The machine's boot script starts no X server when told this. */
        val BOOT_ENV = mapOf("VIRTOLA_X_SERVER" to "native")

        /**
         * Android 8 and later: the server is built for API 26. For
         * comparisons, `adb shell setprop log.tag.VirtolaProotX DEBUG` makes
         * machines started afterwards run their own X server again.
         */
        fun isAvailable(context: Context) =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && binary(context).isFile &&
                !Log.isLoggable("VirtolaProotX", Log.DEBUG)

        private fun binary(context: Context) = File(context.applicationInfo.nativeLibraryDir, "libxvfb.so")

        /**
         * Starts the X server of machine [id] for [session]; output goes to
         * [log]. [onExit] runs if it ends before [close]. Returns null if it
         * does not come up: the machine then starts its own.
         */
        fun start(
            context: Context,
            runtime: ContainerRuntime,
            id: String,
            session: MachineRunner.Session,
            log: File,
            /** Added to the server's environment (GpuBridge.Gpu.xServerEnv). */
            env: Map<String, String>,
            onExit: () -> Unit,
        ): XServer? {
            val rootfs = runtime.rootfsDir(id)
            val d = session.display
            val socketDir = File(rootfs, "tmp/.X11-unix")
            val socket = File(socketDir, "X$d")
            val fbDir = File(rootfs, "tmp/virtola-fb/$d")
            val xkbDir = File(rootfs, "usr/share/X11/xkb")
            // Compiled keyboard maps and the xkbcomp wrapper.
            val tmp = File(context.cacheDir, "x-server/$id")

            socket.delete()
            File(rootfs, "tmp/.X$d-lock").delete()
            MachineInstaller.deleteTree(fbDir.toPath())
            MachineInstaller.deleteTree(tmp.toPath())
            if (!socketDir.isDirectory && !socketDir.mkdirs() || !fbDir.mkdirs() || !tmp.mkdirs()) {
                Log.w(TAG, "Cannot create the X server's directories for $id")
                return null
            }

            // xkbcomp gets the server's paths (-R with the keyboard data, the
            // output file), so they are visible in the machine at the same place.
            val xkbcomp = File(tmp, "xkbcomp")
            xkbcomp.writeText(
                runtime.wrapperScript(
                    id,
                    "/usr/bin/xkbcomp",
                    listOf(
                        ContainerRuntime.Bind(xkbDir.path, xkbDir.path),
                        ContainerRuntime.Bind(tmp.path, tmp.path),
                    ),
                ),
            )

            // The server sends its screen here right after it starts.
            val screenSocket = File(tmp, "screen").path
            val listener = runCatching { HardwareScreen.listen(screenSocket) }
                .onFailure { Log.w(TAG, "No hardware buffers for the screen", it) }
                .getOrNull()
                ?.takeIf { it >= 0 || run { Log.w(TAG, "Cannot listen at $screenSocket ($it)"); false } }
            val screenArgs = if (listener != null) listOf("-ahb", screenSocket) else listOf("-fbdir", fbDir.path)

            val process = ProcessBuilder(
                binary(context).path, ":$d",
                "-screen", "0", "${session.width}x${session.height}x24",
                "-dpi", "96",
                // The lock file would go to /tmp; the display number is ours anyway.
                "-nolock",
                "-nolisten", "tcp",
                "-xkbdir", xkbDir.path,
                *screenArgs.toTypedArray(),
                "+extension", "RANDR",
            ).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(log))
                .apply {
                    environment().apply {
                        put("XTRANS_UNIX_DIR", socketDir.path)
                        put("TMPDIR", tmp.path)
                        // Apps may not execute their own files: the shell reads it.
                        put("XKBCOMP", "/system/bin/sh ${xkbcomp.path}")
                        // Diagnostics: the server itself does not use the GPU (no
                        // Vulkan imports or copies; clients still share buffers via
                        // DRI3), to tell its GPU code's problems from others
                        // (adb shell setprop log.tag.VirtolaXCpuCopy DEBUG).
                        if (Log.isLoggable("VirtolaXCpuCopy", Log.DEBUG)) {
                            put("VFB_GPU_COPY", "0")
                        }
                        putAll(env)
                    }
                }
                .start()
            process.outputStream.close()
            val server = XServer(process, processId(process))

            val deadline = SystemClock.elapsedRealtime() + START_TIMEOUT_MS
            fun fail(): XServer? {
                Log.w(TAG, "The X server of $id did not start; the machine runs its own")
                server.close()
                return null
            }
            if (listener != null) {
                server.screenSocket = screenSocket
                server.screenListener = listener
                var buffer: android.hardware.HardwareBuffer? = null
                while (buffer == null) {
                    if (!process.isAlive || SystemClock.elapsedRealtime() > deadline) return fail()
                    buffer = HardwareScreen.accept(listener, 100)
                }
                server.screen = HardwareScreen(buffer)
                server.acceptScreens(id)
            }
            while (!socket.exists()) {
                if (!process.isAlive || SystemClock.elapsedRealtime() > deadline) return fail()
                Thread.sleep(20)
            }
            Thread {
                val code = process.waitFor()
                if (!server.closing) {
                    Log.e(TAG, "The X server of $id ended (exit $code)")
                    onExit()
                }
            }.apply { name = "x-server-$id"; isDaemon = true }.start()
            Log.i(TAG, "$id shows display :$d from the native X server")
            return server
        }
    }
}
