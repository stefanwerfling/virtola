package app.virtola

import android.content.Context
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.Closeable
import java.io.File

/**
 * Draws a machine's OpenGL on the phone's GPU.
 *
 * libvirgl.so is virglrenderer's vtest server (native/virgl), built for
 * Android. Mesa in the machine sends OpenGL commands to it over a Unix socket
 * (GALLIUM_DRIVER=virpipe); it runs them with OpenGL ES on the GPU, and Mesa
 * reads finished pictures back. Without it, Mesa draws on the CPU (llvmpipe),
 * which is what makes Cinnamon's window effects expensive.
 *
 * The server forks a process for each program that connects, so one crashing
 * program does not take the others with it.
 */
object GpuBridge {
    private const val TAG = "VirtolaGpu"
    private const val SERVER = "libvirgl.so"
    /** Mesa's default vtest socket, relative to the root filesystem. */
    private const val SOCKET = "tmp/.virgl_test"
    private const val START_TIMEOUT_MS = 3000L

    /** Environment that makes Mesa in the machine use the server. */
    val SESSION_ENV = mapOf("GALLIUM_DRIVER" to "virpipe")

    /**
     * Starts the server for a machine; null if it cannot run, and the machine
     * then draws on the CPU. Closing the result ends the server and the
     * processes it forked.
     */
    fun start(context: Context, id: String, rootfs: File): Closeable? {
        val server = File(context.applicationInfo.nativeLibraryDir, SERVER)
        if (!server.canExecute()) return null
        val socket = File(rootfs, SOCKET).apply { delete() }
        val log = File(rootfs.parentFile, "gpu.log")
        val process = try {
            ProcessBuilder(
                server.path, "--use-egl-surfaceless", "--use-gles", "--multi-clients",
                "--socket-path", socket.path,
            ).redirectErrorStream(true).redirectOutput(log).start()
        } catch (e: java.io.IOException) {
            Log.w(TAG, "Cannot start the GPU server for $id", e)
            return null
        }
        val deadline = System.currentTimeMillis() + START_TIMEOUT_MS
        while (!socket.exists() && process.isAlive && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        if (!socket.exists()) {
            Log.w(TAG, "The GPU server for $id did not start; see ${log.path}")
            stop(process, socket)
            return null
        }
        return Closeable { stop(process, socket) }
    }

    private fun stop(process: Process, socket: File) {
        process.destroy()
        // Forked children carry the same command line, socket path included.
        for (pid in serverProcesses(socket)) {
            runCatching { Os.kill(pid, OsConstants.SIGKILL) }
        }
        socket.delete()
    }

    private fun serverProcesses(socket: File): List<Int> =
        File("/proc").listFiles().orEmpty().mapNotNull { dir ->
            val pid = dir.name.toIntOrNull() ?: return@mapNotNull null
            val args = runCatching { File(dir, "cmdline").readText().split('\u0000') }.getOrNull()
            pid.takeIf { args != null && args.first().endsWith("/$SERVER") && socket.path in args }
        }
}
