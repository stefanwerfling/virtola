package app.virtola

import android.system.Os
import android.system.OsConstants
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Measures what running machines use: memory (PSS, so shared libraries are
 * not counted twice), CPU load and process count every [INTERVAL_MS], and
 * disk space now and then. Results go to Flutter as "stats" and "disk"
 * events. The load is a share of the cores the machine may use.
 *
 * It also watches the memory and disk limits (MachineLimits), which
 * Android gives no way to enforce: going over shows a notification.
 * Measuring takes noticeable CPU time with many processes, so while the
 * figures are not shown ([watched]) it only checks the limits, rarely.
 */
class MachineMonitor(
    private val runner: MachineRunner,
    private val runtime: ContainerRuntime,
) {
    private val ticksPerSecond = Os.sysconf(OsConstants._SC_CLK_TCK).coerceAtLeast(1)
    private val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
    private var sampler: Thread? = null

    /** Whether the machine list is on screen; set by the main activity. */
    @Volatile var watched = true

    /** Last CPU time (ticks) per pid, per machine, to compute the load. */
    private val lastTicks = ConcurrentHashMap<String, Map<Int, Long>>()
    private val lastSample = ConcurrentHashMap<String, Long>()
    /** When memory was last measured, and the result, per machine. */
    private val lastMemory = ConcurrentHashMap<String, Pair<Long, Long>>()
    private val lastDisk = ConcurrentHashMap<String, Long>()
    private val lastLimitCheck = ConcurrentHashMap<String, Long>()
    /** A process of each machine whose cores tell whether its affinity still holds. */
    private val probes = ConcurrentHashMap<String, Int>()

    /** Walking a whole root filesystem takes a while: one at a time. */
    private val diskWorker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "disk-usage").apply { isDaemon = true }
    }
    private val diskPending = ConcurrentHashMap.newKeySet<String>()

    /** Starts sampling; it ends by itself when no machine runs. */
    @Synchronized
    fun start() {
        if (sampler?.isAlive == true) return
        sampler = Thread(::sampleLoop).apply { name = "machine-monitor"; isDaemon = true }
            .also { it.start() }
    }

    private fun sampleLoop() {
        while (true) {
            val ids = runner.runningIds()
            if (ids.isEmpty()) {
                synchronized(this) {
                    if (runner.runningIds().isEmpty()) {
                        sampler = null
                        return
                    }
                }
            }
            if (!watched) {
                // A load averaged over the pause would mislead.
                lastTicks.clear()
                lastSample.clear()
                val now = System.currentTimeMillis()
                for (id in ids) {
                    if (now - (lastLimitCheck[id] ?: 0) >= UNWATCHED_CHECK_MS) {
                        lastLimitCheck[id] = now
                        runCatching {
                            val pids = runner.processIds(id)
                            checkMemory(id, pids.sumOf(::memoryKb))
                        }
                    }
                    runCatching { checkCores(id) }
                    if (now - (lastDisk[id] ?: 0) >= UNWATCHED_DISK_MS) refreshDisk(id)
                }
                lastMemory.clear()
                lastLimitCheck.keys.retainAll(ids.toSet())
                probes.keys.retainAll(ids.toSet())
                Thread.sleep(INTERVAL_MS)
                continue
            }
            val now = System.currentTimeMillis()
            for (id in ids) {
                runCatching { sample(id, now) }
                runCatching { checkCores(id) }
                if (now - (lastDisk[id] ?: 0) >= DISK_INTERVAL_MS) refreshDisk(id)
            }
            probes.keys.retainAll(ids.toSet())
            lastTicks.keys.retainAll(ids.toSet())
            lastSample.keys.retainAll(ids.toSet())
            lastMemory.keys.retainAll(ids.toSet())
            Thread.sleep(INTERVAL_MS)
        }
    }

    private fun sample(id: String, now: Long) {
        val pids = runner.processIds(id)
        if (pids.isEmpty()) return
        // smaps_rollup makes the kernel walk all of a process's memory, so
        // memory is measured less often than CPU load.
        val measureMemory = now - (lastMemory[id]?.first ?: 0) >= MEMORY_INTERVAL_MS
        var memoryKb = 0L
        val ticks = HashMap<Int, Long>(pids.size)
        for (pid in pids) {
            if (measureMemory) memoryKb += memoryKb(pid)
            cpuTicks(pid)?.let { ticks[pid] = it }
        }
        if (measureMemory) {
            lastMemory[id] = now to memoryKb
            checkMemory(id, memoryKb)
        } else {
            memoryKb = lastMemory[id]?.second ?: 0
        }
        // Load since the last sample; processes that ended meanwhile are lost.
        val previous = lastTicks[id]
        val since = lastSample[id]
        val cpuPercent = if (previous != null && since != null && now > since) {
            val used = ticks.entries.sumOf { (pid, t) -> (t - (previous[pid] ?: 0)).coerceAtLeast(0) }
            val allowed = runner.limits(id)?.first?.cpus?.size ?: cores
            val available = (now - since) / 1000.0 * ticksPerSecond * allowed
            (used / available * 100).coerceIn(0.0, 100.0)
        } else {
            null
        }
        lastTicks[id] = ticks
        lastSample[id] = now
        EventBus.emit(
            mapOf(
                "type" to "stats",
                "id" to id,
                "memoryMb" to (memoryKb / 1024).toInt(),
                "cpuPercent" to cpuPercent,
                "processes" to pids.size,
            ),
        )
    }

    /** Warns when the machine uses more memory than its limit, and keeps the peak. */
    private fun checkMemory(id: String, memoryKb: Long) {
        val (limits, name, part) = runner.limits(id) ?: return
        val mb = (memoryKb / 1024).toInt()
        val crossed = LimitNotices.check(runner.context, id, name, "memory", mb, limits.memoryMb)
        if (crossed || mb > part.runtime.optInt("memory_peak_mb")) {
            part.change {
                if (crossed) count("memory_over")
                runtime.put("memory_peak_mb", maxOf(mb, runtime.optInt("memory_peak_mb")))
            }
        }
    }

    /**
     * Keeps the machine on its cores. The kernel resets the affinity of
     * the machine's processes when Android moves the app to another group
     * of cores (cpuset), e.g. from the foreground to the background and
     * back; this sets it again then. Only one process is looked at each
     * time (a child of proot: proot itself keeps its affinity).
     */
    private fun checkCores(id: String) {
        val (limits, _, part) = runner.limits(id) ?: return
        val cpus = limits.cpus?.toSet() ?: return
        var probe = probes[id]
        var allowed = probe?.let(CoreSet::allowed)
        if (allowed == null) {
            probe = runner.processIds(id).getOrNull(1) ?: return
            probes[id] = probe
            allowed = CoreSet.allowed(probe) ?: return
        }
        if (cpus.containsAll(allowed)) return
        val pids = runner.processIds(id)
        val ok = CoreSet.apply(limits, pids)
        val now = CoreSet.allowed(probe!!)
        part.change {
            count("cpus_reset")
            runtime.put("cpus_reapplied", ok && now != null && cpus.containsAll(now))
            runtime.put("cpus_found", org.json.JSONArray(allowed.sorted()))
        }
    }

    /** Proportional set size, or the resident size if smaps is not readable. */
    private fun memoryKb(pid: Int): Long {
        val pss = runCatching {
            File("/proc/$pid/smaps_rollup").useLines { lines ->
                lines.firstOrNull { it.startsWith("Pss:") }?.let(::kbValue)
            }
        }.getOrNull()
        if (pss != null) return pss
        return runCatching {
            File("/proc/$pid/status").useLines { lines ->
                lines.firstOrNull { it.startsWith("VmRSS:") }?.let(::kbValue)
            }
        }.getOrNull() ?: 0
    }

    private fun kbValue(line: String): Long? =
        line.substringAfter(':').trim().substringBefore(' ').toLongOrNull()

    /** User + system CPU time of [pid] in clock ticks. */
    private fun cpuTicks(pid: Int): Long? = runCatching {
        // pid (comm) state ppid ...: utime and stime are fields 14 and 15.
        val fields = File("/proc/$pid/stat").readText().substringAfterLast(')').trim().split(' ')
        fields[11].toLong() + fields[12].toLong()
    }.getOrNull()

    /** Measures the machine's disk usage in the background and emits it. */
    fun refreshDisk(id: String) {
        lastDisk[id] = System.currentTimeMillis()
        if (!diskPending.add(id)) return
        diskWorker.execute {
            try {
                val mb = diskUsageMb(id) ?: return@execute
                EventBus.emit(mapOf("type" to "disk", "id" to id, "diskMb" to mb))
                runner.limits(id)?.let { (limits, name, part) ->
                    if (LimitNotices.check(runner.context, id, name, "disk", mb, limits.diskMb)) {
                        part.change { count("disk_over") }
                    }
                }
            } finally {
                diskPending.remove(id)
            }
        }
    }

    private fun diskUsageMb(id: String): Int? {
        val dir = runtime.rootfsDir(id).parentFile ?: return null
        if (!dir.isDirectory) return null
        // toybox du is much faster than walking the tree from Kotlin.
        return runCatching {
            val out = ProcessBuilder("/system/bin/du", "-sk", dir.path)
                .redirectErrorStream(false)
                .start()
                .let { p -> p.inputStream.bufferedReader().use { it.readText() }.also { p.waitFor() } }
            (out.trim().substringBefore('\t').substringBefore(' ').toLong() / 1024).toInt()
        }.getOrNull()
    }

    companion object {
        private const val INTERVAL_MS = 2000L
        private const val DISK_INTERVAL_MS = 60_000L
        private const val MEMORY_INTERVAL_MS = 10_000L
        /** While the figures are not shown: how often the limits are checked. */
        private const val UNWATCHED_CHECK_MS = 30_000L
        private const val UNWATCHED_DISK_MS = 300_000L
    }
}
