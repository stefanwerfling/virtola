package app.virtola

import android.content.Context
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.File

/**
 * Draws a machine's OpenGL on the phone's GPU, in one of two ways.
 *
 * On Adreno (Qualcomm) phones the machine drives the GPU itself: Turnip, a
 * Vulkan driver built for the kernel's KGSL interface (native/turnip), talks
 * to /dev/kgsl-3d0, and Debian's Mesa runs OpenGL on top of it with Zink.
 * That gives OpenGL 4.6 and needs no server. Xvfb has no DRI3, so pictures
 * reach the window through Vulkan's software presentation.
 *
 * Elsewhere (Mali, ...) the app runs libvirgl.so, virglrenderer's vtest
 * server (native/virgl) built for Android. Mesa in the machine sends OpenGL
 * commands to it over a Unix socket (GALLIUM_DRIVER=virpipe); it runs them
 * with OpenGL ES on the GPU, and Mesa reads finished pictures back. Without it, Mesa draws on the CPU (llvmpipe),
 * which is what makes Cinnamon's window effects expensive.
 *
 * The server forks a process for each program that connects, so one crashing
 * program does not take the others with it.
 */
object GpuBridge : MachineServiceType {
    override val id = "gpu"

    override fun open(machine: MachineServiceContext): MachineService? {
        val report = machine.report.part(id)
        if (!machine.useGpu) {
            report.fallback = "turned off for the machine: OpenGL on the CPU"
            return null
        }
        return start(machine.context, machine.id, machine.rootfs, report)
    }

    private const val TAG = "VirtolaGpu"
    private const val SERVER = "libvirgl.so"
    /** Mesa's default vtest socket, relative to the root filesystem. */
    private const val SOCKET = "tmp/.virgl_test"
    private const val START_TIMEOUT_MS = 3000L

    private const val KGSL = "/dev/kgsl-3d0"
    /** The GPU's name as KGSL gives it (e.g. "Adreno740v2"). */
    private const val GPU_MODEL = "/sys/class/kgsl/kgsl-3d0/gpu_model"
    /** Guest path of Turnip's Vulkan driver manifest (from the guest files). */
    private const val TURNIP_ICD = "/usr/share/vulkan/icd.d/virtola_turnip.json"
    /** Guest path of Virtola's Mesa build (from the guest files). */
    private const val MESA_DIR = "/usr/local/lib/virtola/mesa"
    /** Vulkan's loader, which Debian's Mesa always pulls in. */
    private const val VULKAN_LOADER = "usr/lib/aarch64-linux-gnu/libvulkan.so.1"

    /** Environment that makes Mesa in the machine use the server. */
    private val VIRGL_ENV = mapOf("GALLIUM_DRIVER" to "virpipe")

    /** Environment that makes Mesa in the machine use Zink on Turnip. */
    private val TURNIP_ENV = mapOf(
        // Makes the boot script start Cinnamon's full session, and tells
        // libvirtola-gl (native/gl) to let a 2D session use Zink as well.
        "VIRTOLA_GPU" to "turnip",
        "MESA_LOADER_DRIVER_OVERRIDE" to "zink",
        // Only Turnip: Debian's own freedreno driver knows no KGSL.
        "VK_ICD_FILENAMES" to TURNIP_ICD,
        // Virtola's build of Mesa's OpenGL side (native/mesa), Zink only,
        // in place of Debian's; without it, Debian's is used as before.
        "LD_LIBRARY_PATH" to MESA_DIR,
    )

    /** Added to [TURNIP_ENV] for an X server without DRI3 (Xvfb in the machine). */
    private val COPY_PRESENT_ENV = mapOf(
        // Without DRI3, GLX only takes Zink when told it may present
        // without it; otherwise it falls back to drawing nothing.
        "LIBGL_KOPPER_DRI2" to "1",
        // Present by copying, as that server cannot take GPU buffers.
        "MESA_VK_WSI_DEBUG" to "sw",
    )

    /** Added to [TURNIP_ENV] for an X server with DRI3 (XServer in the app). */
    private val DRI3_ENV = mapOf(
        // Firefox draws pages on the CPU unless told otherwise. On the GPU a
        // VP9 video at 720p takes ~100 % CPU instead of ~135 % (S23); without
        // DRI3 every frame is copied back and the GPU is slower than the CPU.
        "MOZ_ACCELERATED" to "1",
        "MOZ_WEBRENDER" to "1",
        // Virtola's VA-API driver (native/va): video decoded on the phone's
        // hardware (VideoBridge.kt). Firefox uses it on its own once it
        // finds a render node (renderNode()) and a hardware EGL device.
        "LIBVA_DRIVER_NAME" to "virtola",
        "LIBVA_DRIVERS_PATH" to "/usr/local/lib/virtola/va",
    )

    /** The way a machine reaches the GPU; closing it ends what it started. */
    class Gpu(
        private val report: HardwareReport.Part,
        private val baseEnv: Map<String, String>,
        private val copyPresentEnv: Map<String, String> = emptyMap(),
        private val dri3Env: Map<String, String> = emptyMap(),
        /** Why DRI3 cannot be used whatever the X server (see [Checks]); null if it can. */
        private val noDri3: String? = null,
        /** Why VA-API cannot be used besides DRI3 (no render node, no driver); null if it can. */
        private val noVaApi: String? = null,
        /** Folders the machine needs to see (the render node). */
        override val binds: List<ContainerRuntime.Bind> = emptyList(),
        /** Environment for XServer in the app (the device DRI3 hands out). */
        val xServerEnv: Map<String, String> = emptyMap(),
        /** Started once the machine boots; what it returns ends it (UbwcHint.testLater). */
        private val onBoot: () -> (() -> Unit) = { {} },
        private val onClose: () -> Unit = {},
    ) : MachineService {
        @Volatile private var endBootWork: () -> Unit = {}

        /**
         * Environment for the machine; with DRI3 its X server takes GPU
         * buffers (XServer), so frames need not be copied through the socket.
         */
        override fun boot(boot: MachineService.Boot): Map<String, String> {
            val whyNoDri3 = if (!boot.dri3) "the machine's own X server has no DRI3" else noDri3
            val whyNoVa = whyNoDri3?.let { "needs DRI3: $it" } ?: noVaApi
            report.change {
                measured.put("presentation", if (whyNoDri3 == null) "dri3" else "copy")
                val checks = measured.optJSONObject("checks") ?: org.json.JSONObject().also { measured.put("checks", it) }
                checks.put("dri3", Checks.answer(whyNoDri3))
                checks.put("va_api", Checks.answer(whyNoVa))
            }
            endBootWork()
            endBootWork = onBoot()
            return baseEnv + if (whyNoDri3 == null) dri3Env else copyPresentEnv
        }

        override fun close() {
            endBootWork()
            onClose()
        }
    }

    /**
     * Gets a machine's OpenGL onto the GPU; null if neither way works, and
     * the machine then draws on the CPU. What it finds and picks goes into
     * [report] (backend "turnip", "virgl" or "none").
     */
    fun start(context: Context, id: String, rootfs: File, report: HardwareReport.Part): Gpu? {
        val kgsl = File(KGSL)
        report.measured
            .put("kgsl", kgsl.exists())
            .put("kgsl_accessible", kgsl.canRead() && kgsl.canWrite())
            .put("gpu_model", runCatching { File(GPU_MODEL).readText().trim() }.getOrNull() ?: org.json.JSONObject.NULL)
            .put("turnip_in_machine", File(rootfs, TURNIP_ICD.removePrefix("/")).isFile)
            .put("vulkan_loader_in_machine", File(rootfs, VULKAN_LOADER).exists())
        // The files first; then whether Turnip really works (GpuProbe).
        val probe = if (whyNoTurnip(rootfs) == null) {
            GpuProbe.result(context, id, rootfs, mapOf("VK_ICD_FILENAMES" to TURNIP_ICD))
        } else {
            null
        }
        report.measured.put("probe", probe?.json ?: org.json.JSONObject.NULL)
        report.measured.put("probe_cached", probe?.cached ?: org.json.JSONObject.NULL)
        // The probe's checks, each on its own; DRI3 and VA-API are added at boot.
        report.measured.put("checks", Checks.of(probe?.json))
        // A probe that cannot run at all decides nothing: Turnip is tried.
        val noTurnip = whyNoTurnip(rootfs) ?: probe?.why
        if (noTurnip == null) {
            val node = renderNode(File(rootfs.parentFile, "render-node"))
            report.measured.put("render_node", node != null)
            report.backend = "turnip"
            // Without a render node, Firefox finds no hardware EGL device
            // and neither uses VA-API nor shows dma-bufs.
            report.fallback = if (node == null) "no render node: Firefox decodes video in software" else null
            Log.i(TAG, "$id uses Zink on Turnip" + if (node != null) " with a render node" else "")
            val vaDriver = File(rootfs, "usr/local/lib/virtola/va/virtola_drv_video.so").isFile
            // The UBWC hint found for this phone so far, tested in the background until one passes.
            val ubwc = UbwcHint.current(context, rootfs)
            val ubwcEnv = ubwc?.let { UbwcHint.env(it.setting) }.orEmpty()
            report.measured.put("ubwc", ubwc?.report()?.put("in_use", ubwc.setting) ?: org.json.JSONObject.NULL)
            return Gpu(
                report, TURNIP_ENV + ubwcEnv, COPY_PRESENT_ENV, DRI3_ENV,
                noDri3 = Checks.whyNoDri3(probe?.json),
                noVaApi = when {
                    node == null -> "no render node"
                    !vaDriver -> "the VA-API driver is not in the machine"
                    else -> null
                },
                binds = node?.binds.orEmpty(),
                // The X server copies the machine's images with its own Turnip.
                xServerEnv = ubwcEnv + if (node != null) mapOf("VFB_DRI3_DEVICE" to KGSL) else emptyMap(),
                onBoot = {
                    if (ubwc == null) {
                        {}
                    } else {
                        UbwcHint.testLater(context, id, rootfs, ubwc, mapOf("VK_ICD_FILENAMES" to TURNIP_ICD), report)
                    }
                },
            )
        }
        val virgl = startVirgl(context, id, rootfs, report)
        report.measured.put("render_node", false)
        report.backend = if (virgl.gpu != null) "virgl" else "none"
        report.fallback = if (virgl.gpu != null) "no Turnip: $noTurnip" else "no Turnip: $noTurnip; no virgl: ${virgl.why}"
        return virgl.gpu
    }

    private class RenderNode(val binds: List<ContainerRuntime.Bind>)

    /**
     * Shows the machine KGSL as a DRM render node, /dev/dri/renderD<minor>,
     * as libdrm finds one: the device file and its sysfs entry (a "drm"
     * folder, the bus, the device tree names). Android denies apps the
     * phone's own DRM nodes (the display's). With it, Mesa gives OpenGL on
     * Zink a hardware EGL device, which Firefox needs to use VA-API and to
     * show the decoded frames (dma-bufs) without copying them. Nothing
     * talks DRM to the device: Zink and Turnip only need to find it, and
     * VA-API programs open it but leave decoding to the driver.
     */
    private fun renderNode(dir: File): RenderNode? = runCatching {
        val rdev = Os.stat(KGSL).st_rdev
        // Linux's dev_t layout (major/minor in <sys/sysmacros.h>).
        val major = ((rdev ushr 8) and 0xfff) or ((rdev ushr 32) and 0xfffff000L)
        val minor = (rdev and 0xff) or ((rdev ushr 12) and 0xffffff00L)
        val name = "renderD$minor"
        MachineInstaller.deleteTree(dir.toPath())
        val dri = File(dir, "dri").apply { mkdirs() }
        Os.symlink(KGSL, File(dri, name).path)
        val device = File(dir, "sys/device")
        File(device, "drm/$name").mkdirs()
        // libdrm only reads the link's last part.
        Os.symlink("../../../bus/platform", File(device, "subsystem").path)
        File(device, "uevent").writeText(
            """
            |DRIVER=kgsl
            |OF_NAME=kgsl-3d0
            |OF_FULLNAME=/soc/qcom,kgsl-3d0
            |OF_COMPATIBLE_0=qcom,kgsl-3d0
            |OF_COMPATIBLE_N=1
            |MODALIAS=of:Nkgsl-3d0T(null)Cqcom,kgsl-3d0
            |""".trimMargin(),
        )
        RenderNode(
            listOf(
                ContainerRuntime.Bind(dri.path, "/dev/dri"),
                ContainerRuntime.Bind(File(dir, "sys").path, "/sys/dev/char/$major:$minor"),
            ),
        )
    }.onFailure { Log.w(TAG, "No render node for the machine", it) }.getOrNull()

    /** Why Turnip cannot run for the machine; null if it can. */
    private fun whyNoTurnip(rootfs: File): String? {
        val kgsl = File(KGSL)
        return when {
            !kgsl.exists() -> "no $KGSL (not an Adreno GPU)"
            !kgsl.canRead() || !kgsl.canWrite() -> "$KGSL not accessible to apps"
            !File(rootfs, TURNIP_ICD.removePrefix("/")).isFile -> "Turnip not installed in the machine"
            !File(rootfs, VULKAN_LOADER).exists() -> "no Vulkan loader in the machine"
            else -> null
        }
    }

    /** The virgl server, or why it does not run. */
    private class Virgl(val gpu: Gpu?, val why: String? = null)

    /**
     * Starts the virgl server for a machine. Closing the result's [Virgl.gpu]
     * ends the server and the processes it forked.
     */
    private fun startVirgl(context: Context, id: String, rootfs: File, report: HardwareReport.Part): Virgl {
        val server = File(context.applicationInfo.nativeLibraryDir, SERVER)
        if (!server.canExecute()) return Virgl(null, "$SERVER missing")
        val socket = File(rootfs, SOCKET).apply { delete() }
        val log = File(rootfs.parentFile, "gpu.log")
        val process = try {
            ProcessBuilder(
                server.path, "--use-egl-surfaceless", "--use-gles", "--multi-clients",
                "--socket-path", socket.path,
            ).redirectErrorStream(true).redirectOutput(log).start()
        } catch (e: java.io.IOException) {
            Log.w(TAG, "Cannot start the GPU server for $id", e)
            return Virgl(null, "cannot start: ${e.message}")
        }
        val deadline = System.currentTimeMillis() + START_TIMEOUT_MS
        while (!socket.exists() && process.isAlive && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        if (!socket.exists()) {
            Log.w(TAG, "The GPU server for $id did not start; see ${log.path}")
            stop(process, socket)
            return Virgl(null, "server did not start (see gpu.log)")
        }
        return Virgl(Gpu(report, VIRGL_ENV) { stop(process, socket) })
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

/**
 * What the GPU probe's checks (native/gpu/virtola-gpu-probe.c) mean for
 * the machine: each on its own in the report, and whether DRI3 can be
 * used. A probe that did not run, or ran without checks, decides nothing:
 * DRI3 is then tried as before.
 */
internal object Checks {
    /** The probe's checks for the report ({} without a probe). */
    fun of(probe: org.json.JSONObject?): org.json.JSONObject {
        val checks = probe?.optJSONObject("checks") ?: return org.json.JSONObject()
        return org.json.JSONObject(checks.toString())
    }

    /** Why DRI3 cannot work, from the checks; null if it can (or nothing is known). */
    fun whyNoDri3(probe: org.json.JSONObject?): String? {
        val checks = probe?.optJSONObject("checks") ?: return null
        // DRI3 hands the X server dma-bufs of images with a modifier.
        for (name in listOf("external_memory", "drm_modifiers")) {
            val check = checks.optJSONObject(name) ?: continue
            if (!check.optBoolean("ok", true)) return "$name: ${check.optString("why", "failed")}"
        }
        return null
    }

    /** {"ok": true} or {"ok": false, "why": ...}. */
    fun answer(why: String?): org.json.JSONObject =
        org.json.JSONObject().put("ok", why == null).apply { if (why != null) put("why", why) }
}
