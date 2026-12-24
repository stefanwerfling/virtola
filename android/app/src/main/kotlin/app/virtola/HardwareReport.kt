package app.virtola

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * What a machine gets of the phone's hardware, as measured on this phone:
 * for each part (GPU, video, ...) the backend in use, why a better one was
 * not (the fallback), what was found when the machine started, and what
 * happened while it ran. Nothing here comes from a list of devices; the
 * bridges fill it in from what they try.
 *
 * Written as JSON to the machine's /var/lib/virtola/hardware.json, for
 * programs in the machine and for comparing phones, and kept up to date
 * while the machine runs.
 */
class HardwareReport(context: Context, rootfs: File) {
    /** One part: filled in by its bridge. */
    inner class Part internal constructor() {
        /** The way the part is used (e.g. "turnip"), or "none". */
        var backend: String = "none"
            set(value) = change { field = value }

        /** Why a better backend is not used; null if none is missing. */
        var fallback: String? = null
            set(value) = change { field = value }

        /** Found at the machine's start. */
        val measured = JSONObject()

        /** What happened while the machine ran. */
        val runtime = JSONObject()

        /** Changes [measured] or [runtime] (or anything else) and writes the report. */
        fun change(block: Part.() -> Unit) {
            synchronized(this@HardwareReport) {
                block()
                if (started) save()
            }
        }

        /** Adds [by] to the counter [key] of [runtime] (inside [change]). */
        fun count(key: String, by: Long = 1) {
            runtime.put(key, runtime.optLong(key) + by)
        }

        /** Adds [entry] to the list [key] of [runtime], keeping the last [keep] (inside [change]). */
        fun recent(entry: JSONObject, key: String = "recent", keep: Int = 10) {
            val list = runtime.optJSONArray(key) ?: org.json.JSONArray().also { runtime.put(key, it) }
            list.put(entry)
            while (list.length() > keep) list.remove(0)
        }

        internal fun json() = JSONObject()
            .put("backend", backend)
            .put("fallback", fallback ?: JSONObject.NULL)
            .put("measured", measured)
            .put("runtime", runtime)
    }

    private val file = File(rootfs, GUEST_PATH.removePrefix("/"))
    private val device = device(context)
    private val parts = LinkedHashMap<String, Part>()
    private val created = timestamp()
    private var started = false

    /** The part [id], made on first use. */
    @Synchronized
    fun part(id: String): Part = parts.getOrPut(id) { Part() }

    /** Writes the report once the bridges have filled in the start; from then on after every change. */
    @Synchronized
    fun publish() {
        started = true
        save()
    }

    @Synchronized
    fun json(): JSONObject = JSONObject()
        .put("version", VERSION)
        .put("started", created)
        .put("updated", timestamp())
        .put("device", device)
        .put("parts", JSONObject().apply { parts.forEach { (id, part) -> put(id, part.json()) } })

    private fun save() {
        runCatching {
            // Readable by the machine's users, not only its root.
            file.parentFile?.let { it.mkdirs(); it.setReadable(true, false); it.setExecutable(true, false) }
            val temporary = File(file.path + ".tmp")
            temporary.writeText(json().toString(2) + "\n")
            temporary.setReadable(true, false)
            if (!temporary.renameTo(file)) throw java.io.IOException("cannot replace ${file.path}")
        }.onFailure { Log.w(TAG, "Cannot write the hardware report", it) }
    }

    companion object {
        private const val TAG = "VirtolaHardware"
        const val GUEST_PATH = "/var/lib/virtola/hardware.json"
        private const val VERSION = 1

        /** The phone itself: what tells phones apart in a comparison. */
        private fun device(context: Context): JSONObject {
            val vulkan = context.packageManager.systemAvailableFeatures
                .firstOrNull { it.name == PackageManager.FEATURE_VULKAN_HARDWARE_VERSION }?.version
            return JSONObject()
                .put("manufacturer", Build.MANUFACTURER)
                .put("model", Build.MODEL)
                .put("device", Build.DEVICE)
                .put("board", Build.BOARD)
                .put("soc", if (Build.VERSION.SDK_INT >= 31) "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}" else Build.HARDWARE)
                .put("android", Build.VERSION.RELEASE)
                .put("sdk", Build.VERSION.SDK_INT)
                .put("abis", JSONArray(Build.SUPPORTED_ABIS.toList()))
                // Android's own Vulkan driver, as the phone declares it.
                .put("vulkan", vulkan?.let { "${it ushr 22}.${(it ushr 12) and 0x3ff}.${it and 0xfff}" } ?: JSONObject.NULL)
        }

        fun timestamp(): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date())
    }
}
