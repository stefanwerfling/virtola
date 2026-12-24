package app.virtola

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * What a machine may use: its cores, memory and disk, as set for it.
 *
 * Android gives apps no control groups, so only the cores are a hard
 * limit: the machine's processes run on [cores] of the phone's cores (the
 * fastest), set as their CPU affinity when the machine starts, which every
 * process inherits; programs in the machine see that many (nproc). The
 * kernel drops it when Android moves the app between groups of cores;
 * MachineMonitor then sets it again within a few seconds. Memory
 * and disk are watched instead (MachineMonitor): going over the limit
 * shows a notification, nothing is stopped or refused. Android itself ends
 * the machine if the phone runs out of memory.
 */
class MachineLimits(
    /** Cores the machine may use; 0 or all of the phone's for no limit. */
    val cores: Int,
    /** Memory (PSS of its processes) above which Virtola warns; 0 for none. */
    val memoryMb: Int,
    /** Disk space (its folder) above which Virtola warns; 0 for none. */
    val diskMb: Int,
) {
    /** The cores the machine runs on, by number; null for all of them. */
    val cpus: List<Int>? = CoreSet.fastest(cores)

    /** For the hardware report, part [ID]. */
    fun report(part: HardwareReport.Part) = part.change {
        backend = "affinity"
        fallback = when {
            cpus != null && !CoreSet.taskset.canExecute() -> "no taskset: the cores are not limited"
            else -> null
        }
        measured.put("phone_cores", CoreSet.count)
        measured.put("cores", if (cpus != null) cpus.size else CoreSet.count)
        measured.put("cpus", if (cpus != null) JSONArray(cpus) else JSONArray((0 until CoreSet.count).toList()))
        measured.put("cores_enforced", cpus != null && CoreSet.taskset.canExecute())
        measured.put("memory_mb", memoryMb)
        measured.put("memory_enforced", false)
        measured.put("disk_mb", diskMb)
        measured.put("disk_enforced", false)
        listOf("memory_over", "disk_over").forEach { runtime.put(it, 0) }
        runtime.put("memory_peak_mb", 0)
        runtime.put("cpus_reset", 0)
        runtime.put("cpus_reapplied", JSONObject.NULL)
    }

    /**
     * The command that starts [command] on the machine's cores: through
     * toybox taskset, which sets its own affinity and then runs proot.
     */
    fun wrap(command: List<String>): List<String> {
        val cpus = cpus ?: return command
        if (!CoreSet.taskset.canExecute()) return command
        val mask = cpus.fold(0L) { m, c -> m or (1L shl c) }
        return listOf(CoreSet.taskset.path, java.lang.Long.toHexString(mask)) + command
    }

    companion object {
        const val ID = "limits"
    }
}

/** The phone's cores. */
object CoreSet {
    private const val TAG = "VirtolaLimits"
    val taskset = File("/system/bin/taskset")
    val count: Int = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)

    /** Maximum frequency per core, as the kernel tells it (0 if it does not). */
    private val speeds: List<Long> by lazy {
        (0 until count).map { cpu ->
            runCatching {
                File("/sys/devices/system/cpu/cpu$cpu/cpufreq/cpuinfo_max_freq").readText().trim().toLong()
            }.getOrDefault(0L)
        }
    }

    /**
     * The [n] fastest cores (the higher numbered of equally fast ones,
     * which phones give the bigger cores), ascending; null if [n] is all of them.
     */
    fun fastest(n: Int): List<Int>? =
        fastest(n, speeds)?.also { Log.i(TAG, "Cores $it of $count (max kHz $speeds)") }

    /** [fastest] for cores of the given [speeds] (one per core). */
    internal fun fastest(n: Int, speeds: List<Long>): List<Int>? {
        if (n <= 0 || n >= speeds.size) return null
        return speeds.indices.sortedWith(compareByDescending<Int> { speeds[it] }.thenByDescending { it })
            .take(n).sorted()
    }

    /**
     * Sets the machine's cores again for [pids] and all their threads
     * (taskset -a -p, one run for all); false if it failed. The kernel
     * refuses cores outside the app's current cpuset (in the background,
     * only the small ones), and the processes keep those of the cpuset.
     */
    fun apply(limits: MachineLimits, pids: List<Int>): Boolean {
        val cpus = limits.cpus ?: return true
        if (!taskset.canExecute() || pids.isEmpty()) return false
        val mask = java.lang.Long.toHexString(cpus.fold(0L) { m, c -> m or (1L shl c) })
        val script = pids.joinToString("; ") { "${taskset.path} -a -p $mask $it >/dev/null 2>&1" }
        return runCatching {
            val p = ProcessBuilder("/system/bin/sh", "-c", script).redirectErrorStream(true).start()
            p.inputStream.readBytes()
            p.waitFor() == 0
        }.getOrDefault(false)
    }

    /** The cores [pid] may run on (/proc/<pid>/status), or null. */
    fun allowed(pid: Int): Set<Int>? = runCatching {
        File("/proc/$pid/status").useLines { lines ->
            lines.firstOrNull { it.startsWith("Cpus_allowed_list:") }?.substringAfter(':')?.trim()
        }?.let(::parseList)
    }.getOrNull()

    /** "0-2,5" -> {0, 1, 2, 5}. */
    fun parseList(list: String): Set<Int> = list.split(',').filter { it.isNotBlank() }.flatMap { range ->
        val parts = range.trim().split('-')
        val from = parts[0].toInt()
        val to = parts.getOrNull(1)?.toInt() ?: from
        (from..to).toList()
    }.toSet()
}

/** Tells the user when a machine goes over its memory or disk limit, once each time. */
object LimitNotices {
    private const val CHANNEL = "machine-limits"
    private const val TAG = "VirtolaLimits"

    /** Machines (and which limit) currently over, so each crossing tells once. */
    private val over = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * Reports [usedMb] against [limitMb] for [what] ("memory" or "disk");
     * returns true when it just went over. Back under 90 % ends the crossing.
     */
    fun check(context: Context, machineId: String, name: String, what: String, usedMb: Int, limitMb: Int): Boolean {
        if (limitMb <= 0) return false
        val key = "$machineId:$what"
        if (usedMb > limitMb) {
            if (!over.add(key)) return false
            post(context, machineId, name, what, usedMb, limitMb)
            return true
        }
        if (usedMb < limitMb * 9 / 10 && over.remove(key)) cancel(context, key)
        return false
    }

    /** A machine stopped: its notices go. */
    fun clear(context: Context, machineId: String) {
        listOf("memory", "disk").forEach { what ->
            if (over.remove("$machineId:$what")) cancel(context, "$machineId:$what")
        }
    }

    private fun post(context: Context, machineId: String, name: String, what: String, usedMb: Int, limitMb: Int) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Machine limits", NotificationManager.IMPORTANCE_DEFAULT),
        )
        val text = when (what) {
            "memory" -> "Uses ${gb(usedMb)} GB of memory, more than its ${gb(limitMb)} GB. " +
                "Android may end it if the phone runs short."
            else -> "Takes ${gb(usedMb)} GB of storage, more than its ${gb(limitMb)} GB."
        }
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
            PendingIntent.getActivity(context, key(machineId, what), it, PendingIntent.FLAG_IMMUTABLE)
        }
        val notification = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("$name is over its ${if (what == "memory") "memory" else "disk"} limit")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setOnlyAlertOnce(true)
            .apply { open?.let(::setContentIntent) }
            .build()
        runCatching { manager.notify("$machineId:$what", 0, notification) }
            .onFailure { Log.w(TAG, "Cannot post the limit notice", it) }
    }

    private fun cancel(context: Context, key: String) {
        context.getSystemService(NotificationManager::class.java).cancel(key, 0)
    }

    private fun key(machineId: String, what: String) = "$machineId:$what".hashCode()

    private fun gb(mb: Int) = "%.1f".format(java.util.Locale.ROOT, mb / 1024.0)
}
