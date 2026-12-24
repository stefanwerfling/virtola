package app.virtola

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * Whether Turnip works on this phone: virtola-gpu-probe (native/gpu) run
 * in the machine, which creates a Vulkan device and has the GPU fill a
 * buffer. That KGSL is there and Turnip is installed does not mean it
 * works: an Adreno Turnip does not know, or a kernel lacking what it
 * needs, shows only when the GPU is used, and then as a black desktop.
 *
 * The answer depends on the GPU, the kernel, Turnip and the probe, not on
 * the machine, so it is kept (in the app's files) until one of them
 * changes; the probe takes a second or two.
 */
object GpuProbe {
    private const val TAG = "VirtolaGpu"
    private const val PROBE = "/usr/local/bin/virtola-gpu-probe"
    private const val TURNIP = "usr/local/lib/virtola/libvulkan_virtola_turnip.so"
    private const val CACHE = "gpu-probe.json"
    private const val TIMEOUT_MINUTES = 1L

    /** What the probe found: [ok], and its JSON (with "step" if not ok). */
    class Result(val ok: Boolean, val json: JSONObject, val cached: Boolean) {
        /** Why Turnip does not work, for the report; null if it does. */
        val why: String?
            get() = if (ok) null else "Turnip does not work on this GPU: " +
                json.optString("step", "the probe failed") +
                json.optInt("result").let { if (it != 0) " ($it)" else "" }
    }

    /** The probe's answer for [machineId]'s Turnip, run now if not known yet; null if it cannot run. */
    @Synchronized
    fun result(context: Context, machineId: String, rootfs: File, env: Map<String, String>): Result? {
        val probe = File(rootfs, PROBE.removePrefix("/"))
        val turnip = File(rootfs, TURNIP)
        if (!probe.isFile || !turnip.isFile) return null
        val key = key(probe, turnip)
        val cache = File(context.filesDir, CACHE)
        runCatching { JSONObject(cache.readText()) }.getOrNull()?.let { saved ->
            if (saved.optString("key") == key) {
                val json = saved.getJSONObject("result")
                return Result(json.optBoolean("ok"), json, cached = true)
            }
        }
        val started = System.currentTimeMillis()
        val run = runCatching {
            Virtola.runtime(context).exec(machineId, PROBE, TIMEOUT_MINUTES, env)
        }.getOrElse {
            Log.w(TAG, "Cannot run the GPU probe", it)
            return null
        }
        val answer = parse(run.output)
        val json = answer
            ?: JSONObject().put("ok", false).put("step", "the probe ended without an answer (exit ${run.exitCode})")
                .put("output", run.output.takeLast(500))
        json.put("probe_ms", System.currentTimeMillis() - started)
        Log.i(TAG, "GPU probe: $json")
        // Kept only when the probe answered itself: a crash or timeout may
        // pass, so it runs again at the next start.
        if (answer != null) {
            runCatching {
                val tmp = File(cache.path + ".tmp")
                tmp.writeText(JSONObject().put("key", key).put("result", json).toString())
                tmp.renameTo(cache)
            }
        }
        return Result(json.optBoolean("ok"), json, cached = false)
    }

    /** The probe's line among Mesa's messages: the last JSON object. */
    internal fun parse(output: String): JSONObject? = output.lines().asReversed()
        .map { it.trim() }
        .firstOrNull { it.startsWith("{") && it.endsWith("}") }
        ?.let { runCatching { JSONObject(it) }.getOrNull() }

    /** What the answer depends on. */
    private fun key(probe: File, turnip: File): String {
        val gpu = runCatching { File("/sys/class/kgsl/kgsl-3d0/gpu_model").readText().trim() }.getOrDefault("")
        val digest = MessageDigest.getInstance("SHA-256")
        listOf(probe, turnip).forEach { f -> f.inputStream().use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        } }
        val files = digest.digest().joinToString("") { "%02x".format(it) }.take(16)
        return "$gpu|${System.getProperty("os.version")}|$files"
    }
}
