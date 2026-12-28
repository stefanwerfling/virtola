package app.virtola

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Picks Turnip's TP_UBWC_FLAG_HINT for this phone by trying it.
 *
 * The hint is a GPU-wide register that the phone's own Adreno driver
 * writes as well. When Turnip uses another value than that driver, some
 * copies of compressed (UBWC) images read 0,0,0,0, e.g. WebGL readPixels
 * every 30 s or so (native/turnip/ubwc-flag-hint.patch). Which value is
 * right depends on the driver's version, so it is only known for the S23,
 * whose value Turnip has as its default for the a740.
 *
 * A machine starts with the setting found so far ([SETTINGS], in order),
 * and until one has passed, `virtola-gpu-probe --ubwc` tests it in the
 * background for some minutes while the desktop runs, as it does what
 * failed (clear and copy one pixel, over and over). A failed read moves
 * on to the next setting for the next start; the last one turns UBWC off,
 * which costs speed and memory bandwidth but never read zeros. A setting
 * that passed is kept until the GPU, the kernel (and with it the phone's
 * driver) or Turnip changes.
 */
internal object UbwcHint {
    private const val TAG = "VirtolaGpu"
    private const val PROBE = "/usr/local/bin/virtola-gpu-probe"
    private const val TURNIP = "usr/local/lib/virtola/libvulkan_virtola_turnip.so"
    private const val STATE = "gpu-ubwc.json"

    /** Wait before testing, so the desktop starts first. */
    private const val DELAY_MS = 60_000L
    /** How long a test runs: failures come every 30 s or so, at times minutes apart. */
    private const val TEST_SECONDS = 300
    private const val TIMEOUT_MS = (TEST_SECONDS + 120) * 1000L

    /** The settings in the order tried: Turnip's default, the hint on, off, UBWC off. */
    val SETTINGS = listOf("default", "1", "0", "noubwc")

    /** The environment for Turnip with [setting], in the machine and in the X server. */
    fun env(setting: String): Map<String, String> = when (setting) {
        "0", "1" -> mapOf("TU_UBWC_FLAG_HINT" to setting)
        "noubwc" -> mapOf("TU_DEBUG" to "noubwc")
        else -> emptyMap()
    }

    /** What is known for one GPU, kernel and Turnip. */
    data class State(val key: String, val setting: String, val passed: Boolean, val tests: JSONArray) {
        fun json(): JSONObject =
            JSONObject().put("key", key).put("setting", setting).put("passed", passed).put("tests", tests)

        /** For the report. */
        fun report(): JSONObject = JSONObject().put("setting", setting).put("passed", passed)
            .put("tests", JSONArray(tests.toString()))

        /** What comes after a test that found [failures] wrong reads. */
        fun after(test: JSONObject, failures: Long): State {
            val tests = JSONArray(tests.toString()).put(test)
            if (failures == 0L) return State(key, setting, passed = true, tests)
            val next = SETTINGS.indexOf(setting) + 1
            // Nothing left after UBWC off: it stays, as the best there is.
            return State(key, SETTINGS.getOrElse(next) { setting }, passed = false, tests)
        }

        companion object {
            fun new(key: String) = State(key, SETTINGS.first(), passed = false, JSONArray())

            /** [saved] if it is for [key], else a new one. */
            fun of(saved: JSONObject?, key: String): State {
                if (saved == null || saved.optString("key") != key) return new(key)
                val setting = saved.optString("setting").takeIf { it in SETTINGS } ?: return new(key)
                return State(key, setting, saved.optBoolean("passed"), saved.optJSONArray("tests") ?: JSONArray())
            }
        }
    }

    /** Wrong reads in a probe's --ubwc answer; null if it did not answer. */
    internal fun failures(answer: JSONObject?): Long? {
        val ubwc = answer?.takeIf { it.optBoolean("ok") }?.optJSONObject("ubwc") ?: return null
        if (!ubwc.has("frames") || ubwc.optLong("frames") == 0L) return null
        return ubwc.optLong("zero_reads") + ubwc.optLong("wrong_reads")
    }

    /** The setting for a machine starting now on Turnip; null without Turnip or the probe. */
    @Synchronized
    fun current(context: Context, rootfs: File): State? {
        val key = key(rootfs) ?: return null
        return State.of(load(context), key)
    }

    /**
     * Tests [state]'s setting in the background, unless it passed already;
     * what it finds is saved and put into [report]. The returned closer
     * ends a test still running (when the machine stops).
     */
    fun testLater(
        context: Context,
        machineId: String,
        rootfs: File,
        state: State,
        env: Map<String, String>,
        report: HardwareReport.Part,
    ): () -> Unit {
        if (state.passed) return {}
        val log = File(rootfs.parentFile, "gpu-ubwc.log")
        var process: Process? = null
        var closed = false
        val lock = Object()
        val thread = Thread({
            try {
                Thread.sleep(DELAY_MS)
                val started = synchronized(lock) {
                    if (closed) return@Thread
                    log.delete()
                    Virtola.runtime(context).startProcess(
                        machineId, "$PROBE --ubwc $TEST_SECONDS", log, env + env(state.setting),
                    ).also { process = it }
                }
                if (!started.waitFor(TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                    started.destroy()
                    Log.w(TAG, "The UBWC test did not end")
                    return@Thread
                }
                if (synchronized(lock) { closed }) return@Thread
                val answer = GpuProbe.parse(runCatching { log.readText() }.getOrDefault(""))
                val failures = failures(answer)
                if (failures == null) {
                    // A probe that crashed says nothing about the hint: tried again next time.
                    Log.w(TAG, "The UBWC test ended without an answer (exit ${started.exitValue()})")
                    return@Thread
                }
                val test = JSONObject(answer!!.getJSONObject("ubwc").toString())
                    .put("setting", state.setting)
                    .put("at", System.currentTimeMillis() / 1000)
                val next = save(context, state, test, failures)
                Log.i(TAG, "UBWC test of ${state.setting}: $failures wrong reads; next ${next.setting}")
                report.change { measured.put("ubwc", next.report().put("in_use", state.setting)) }
            } catch (_: InterruptedException) {
            } catch (e: Exception) {
                Log.w(TAG, "UBWC test failed", e)
            }
        }, "ubwc-test")
        thread.isDaemon = true
        thread.start()
        return {
            synchronized(lock) {
                closed = true
                process?.destroy()
            }
            thread.interrupt()
        }
    }

    @Synchronized
    private fun save(context: Context, tested: State, test: JSONObject, failures: Long): State {
        // Another machine may have moved on meanwhile; this test was of [tested].
        val now = State.of(load(context), tested.key)
        val next = if (now.setting == tested.setting) now.after(test, failures) else now
        runCatching {
            val file = File(context.filesDir, STATE)
            val tmp = File(file.path + ".tmp")
            tmp.writeText(next.json().toString())
            tmp.renameTo(file)
        }.onFailure { Log.w(TAG, "Cannot save the UBWC setting", it) }
        return next
    }

    private fun load(context: Context): JSONObject? =
        runCatching { JSONObject(File(context.filesDir, STATE).readText()) }.getOrNull()

    /** What the right setting depends on: GPU, kernel (the phone's driver comes with it), Turnip; null without the probe. */
    private fun key(rootfs: File): String? {
        val turnip = File(rootfs, TURNIP)
        if (!turnip.isFile || !File(rootfs, PROBE.removePrefix("/")).isFile) return null
        val gpu = runCatching { File("/sys/class/kgsl/kgsl-3d0/gpu_model").readText().trim() }.getOrDefault("")
        val digest = MessageDigest.getInstance("SHA-256")
        turnip.inputStream().use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        val hash = digest.digest().joinToString("") { "%02x".format(it) }.take(16)
        return "$gpu|${System.getProperty("os.version")}|$hash"
    }
}
