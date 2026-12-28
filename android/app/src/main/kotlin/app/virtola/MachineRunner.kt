package app.virtola

import android.content.Context
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** The Linux process id of [process], or null if it cannot be found. */
internal fun processId(process: Process): Int? = runCatching {
    process.javaClass.getDeclaredField("pid").apply { isAccessible = true }.getInt(process)
}.getOrNull()

/**
 * Starts and stops machines. A running container is one long-lived proot
 * process executing the machine's boot script.
 */
class MachineRunner(
    val context: Context,
    private val runtime: ContainerRuntime,
) {
    /**
     * A running desktop: X [display] of [width] x [height] pixels, shown with
     * [margin] device pixels of free space on every side of the screen.
     */
    data class Session(val display: Int, val width: Int, val height: Int, val margin: Int = 0) {
        fun toMap() = mapOf("display" to display, "width" to width, "height" to height, "margin" to margin)
    }

    private class Running(
        val process: Process,
        val session: Session,
        /** The machine's services (MachineServices) and X server, in the order they opened. */
        val opened: List<java.io.Closeable>,
        /** The X server outside the machine; null if the machine runs its own. */
        val xServer: XServer?,
        /** The desktop's monitors; null with one fixed screen. */
        val monitors: Monitors?,
        val externalScreens: ExternalScreens?,
        /** Locked machines leave no pictures of their screen behind. */
        val locked: Boolean,
        /** The machine's name, for the notification. */
        val name: String,
        val limits: MachineLimits,
        /** The hardware report's part for [limits]. */
        val limitsReport: HardwareReport.Part,
        @Volatile var stopRequested: Boolean = false,
        /** Counted down once the machine has ended and its home is sealed. */
        val ended: java.util.concurrent.CountDownLatch = java.util.concurrent.CountDownLatch(1),
        /** Why the machine was stopped by Virtola itself, shown as an error. */
        @Volatile var failure: String? = null,
    )

    private val running = ConcurrentHashMap<String, Running>()

    init {
        // Encrypted homes left open when the app was killed are sealed again.
        Thread {
            File(context.filesDir, "machines").listFiles().orEmpty().forEach { dir ->
                if (!HomeVault.exists(dir)) return@forEach
                synchronized(this) {
                    if (isRunning(dir.name)) return@synchronized
                    runCatching { HomeVault.recover(dir.name, dir, runtime.rootfsDir(dir.name)) }
                        .onFailure { android.util.Log.e(TAG, "Cannot seal the home of ${dir.name}", it) }
                }
            }
        }.apply { name = "vault-recovery" }.start()
    }

    fun runningIds(): List<String> = running.keys.toList()

    /** Running machines with their desktop session, for Flutter. */
    fun sessions(): List<Map<String, Any>> =
        running.map { (id, r) -> r.session.toMap() + ("id" to id) }
    fun activeCount() = running.size

    /** A running machine as the notification shows it. */
    data class Active(val id: String, val name: String, val locked: Boolean)

    fun active(): List<Active> = running.map { (id, r) -> Active(id, r.name, r.locked) }
        .sortedBy { it.name.lowercase() }
    fun isRunning(id: String) = running.containsKey(id)

    private fun machineDir(id: String) = File(context.filesDir, "machines/$id")
    fun consoleLog(id: String) = File(machineDir(id), "console.log")

    fun session(id: String): Session? = running[id]?.session

    /** A running machine's limits, its name and their report part (MachineMonitor watches them). */
    fun limits(id: String): Triple<MachineLimits, String, HardwareReport.Part>? =
        running[id]?.let { Triple(it.limits, it.name, it.limitsReport) }

    /**
     * A picture of the machine's desktop as JPEG: taken now while it runs,
     * else the one saved when it last ran; null if there is none.
     */
    fun preview(id: String): ByteArray? {
        if (running[id]?.locked == true) return null
        val s = session(id)
        if (s != null) capturePreview(id, s)?.let { return it }
        return DesktopPreview.saved(machineDir(id)).takeIf { it.exists() }?.readBytes()
    }

    /** Unix socket of the machine's X server, as seen from Android. */
    fun xSocket(id: String, s: Session) =
        File(runtime.rootfsDir(id), "tmp/.X11-unix/X${s.display}")

    /** The screen in a hardware buffer, if the X server runs outside the machine. */
    fun screen(id: String): HardwareScreen? = running[id]?.xServer?.screen

    /** The X server outside the machine, if it runs there. */
    fun xServer(id: String): XServer? = running[id]?.xServer

    /** The machine's monitors, if it can have several. */
    fun monitors(id: String): Monitors? = running[id]?.monitors

    /** The machine's desktop on connected displays, if it can have several monitors. */
    fun externalScreens(id: String): ExternalScreens? = running[id]?.externalScreens

    private fun capturePreview(id: String, s: Session): ByteArray? =
        screen(id)?.let { DesktopPreview.capture(it, machineDir(id)) }
            ?: DesktopPreview.capture(framebuffer(id, s), machineDir(id))

    /** Xvfb framebuffer (XWD format), as seen from Android. */
    fun framebuffer(id: String, s: Session) =
        File(runtime.rootfsDir(id), "tmp/virtola-fb/${s.display}/Xvfb_screen0")

    /**
     * Starts the machine with a [width] x [height] desktop, shown [margin] pixels
     * away from the screen edges; throws if it cannot start. With [useGpu],
     * OpenGL runs on the phone's GPU (see GpuBridge), else on the CPU.
     *
     * An encrypted home is decrypted first, with [password] or, if null, the
     * fingerprint / screen lock the user just gave (see HomeVault).
     */
    @Synchronized
    fun start(
        id: String,
        width: Int,
        height: Int,
        margin: Int = 0,
        shareStorage: Boolean = false,
        useGpu: Boolean = true,
        locked: Boolean = false,
        password: String? = null,
        /** Linux's language, e.g. "de_DE.UTF-8"; null for the phone's. */
        locale: String? = null,
        machineName: String = id,
        limits: MachineLimits = MachineLimits(0, 0, 0),
    ) {
        MachineInstaller.validateId(id)
        if (running.containsKey(id)) return
        val installer = Virtola.installer(context)
        check(installer.isInstalled(id)) { "The machine is not set up yet." }
        check(!installer.isInstalling(id)) { "The machine is being set up." }
        check(!installer.isExporting(id)) { "The machine is being exported." }
        check(!installer.isDeleting(id)) { "The machine is being deleted." }
        val encrypted = HomeVault.exists(machineDir(id))
        if (encrypted) {
            val key = homeKey(id, password)
            // Undoes itself on failure: no partial plain home is left behind.
            HomeVault.unseal(id, machineDir(id), runtime.rootfsDir(id), key)
        }
        // From here on, a failure must undo every step taken so far: no
        // helper left running, no home left decrypted.
        val opened = ArrayList<java.io.Closeable>()
        var started: Process? = null
        val (entry, log) = try {
            // A picture of a screen that is now protected must not stay around.
            if (locked || encrypted) DesktopPreview.saved(machineDir(id)).delete()

            ensureBootScript(runtime.rootfsDir(id))
            GuestFiles.install(context, runtime.rootfsDir(id))
            // Shared memory does not outlive the machine, as on a real system.
            MachineInstaller.deleteTree(runtime.shmDir(id).toPath())
            val log = consoleLog(id)
            trimLog(log)
            log.appendText("\n$START_MARKER ${java.util.Date()} ---\n")

            val session = Session(
                freeDisplay(),
                width.coerceIn(640, 7680),
                height.coerceIn(480, 4320),
                margin.coerceAtLeast(0),
            )
            val hardware = HardwareReport(context, runtime.rootfsDir(id))
            val machine = MachineServiceContext(context.applicationContext, id, runtime.rootfsDir(id), hardware, useGpu)
            val services = MachineServices.types.mapNotNull { type -> type.open(machine)?.also { opened += it } }
            val gpu = services.filterIsInstance<GpuBridge.Gpu>().firstOrNull()
            val xServer = if (canRunNativeX(runtime.rootfsDir(id))) {
                XServer.start(context, runtime, id, session, log, gpu?.xServerEnv.orEmpty()) {
                    running[id]?.let { r ->
                        r.failure = r.failure ?: "The X server stopped unexpectedly. ${lastLines(log)}".trim()
                        stop(id)
                    }
                }?.also { opened += it }
            } else {
                null
            }
            // Several monitors need the screen in a hardware buffer, which can grow.
            val monitors = xServer?.takeIf { it.screen != null }?.let {
                Monitors(context, id, xSocket(id, session), session.width, session.height).also { m -> opened += m }
            }
            // The desktop on the connected displays, unlocked machines right away.
            val externalScreens = monitors?.let {
                ExternalScreens(context, id, it, locked || encrypted).also { s -> opened += s }
            }
            val boot = MachineService.Boot(dri3 = xServer != null, gpu = hardware.part(GpuBridge.id).backend)
            val serviceEnv = services.fold(emptyMap<String, String>()) { env, service -> env + service.boot(boot) }
            val process = runtime.startProcess(
                id,
                // Language and time zone first, if they changed (a few
                // seconds the first time a language is used).
                "/bin/sh $SETTINGS_SCRIPT; exec /bin/sh $BOOT_SCRIPT",
                log,
                binds = sharedStorageBinds(id, shareStorage) + services.flatMap { it.binds },
                wrap = limits::wrap,
                env = mapOf(
                    "VIRTOLA_DISPLAY" to session.display.toString(),
                    "VIRTOLA_WIDTH" to session.width.toString(),
                    "VIRTOLA_HEIGHT" to session.height.toString(),
                    "VIRTOLA_USER" to MachineInstaller.DESKTOP_USER,
                    "VIRTOLA_LOCALE" to (locale ?: MachineInstaller.androidLocale()),
                    // The time zone always follows the phone's.
                    "VIRTOLA_TZ" to java.util.TimeZone.getDefault().id,
                ) + FIREFOX_ENV + serviceEnv + (if (xServer != null) XServer.BOOT_ENV else emptyMap()),
            ).also { started = it }
            services.forEach { it.started() }
            val limitsReport = hardware.part(MachineLimits.ID)
            limits.report(limitsReport)
            hardware.publish()
            Running(
                process, session, opened.toList(), xServer, monitors, externalScreens, locked || encrypted, machineName, limits, limitsReport,
            ) to log
        } catch (e: Exception) {
            started?.let { p ->
                processId(p)?.let { root -> (guestProcesses(root) + root).forEach { signal(it, OsConstants.SIGKILL) } }
                    ?: p.destroy()
                p.waitFor(5, TimeUnit.SECONDS)
            }
            closeAll(opened)
            if (encrypted) {
                runCatching { HomeVault.seal(id, machineDir(id), runtime.rootfsDir(id)) }
                    .onFailure { android.util.Log.e(TAG, "Cannot seal the home of $id after a failed start", it) }
            }
            throw e
        }
        val process = entry.process
        val session = entry.session
        running[id] = entry
        // An X server that ended before this point found no machine to stop.
        if (entry.xServer?.isAlive == false) {
            entry.failure = "The X server stopped unexpectedly. ${lastLines(log)}".trim()
            stop(id)
        }
        emitStatus(id, running = true, session = session)
        ContainerService.update(context)
        watchForSessionFailure(id, entry, log)
        Virtola.monitor(context).start()

        Thread {
            val code = process.waitFor()
            running.remove(id, entry)
            closeAll(entry.opened)
            if (HomeVault.exists(machineDir(id))) {
                runCatching { HomeVault.seal(id, machineDir(id), runtime.rootfsDir(id)) }
                    .onFailure {
                        android.util.Log.e(TAG, "Cannot seal the home of $id", it)
                        entry.failure = entry.failure ?: "The home folder could not be encrypted: ${it.message}"
                    }
            }
            val message = when {
                entry.failure != null -> entry.failure
                entry.stopRequested || code == 0 -> null
                else -> "Stopped unexpectedly (exit $code). ${lastLines(log)}".trim()
            }
            LimitNotices.clear(context, id)
            emitStatus(id, running = false, message = message)
            ContainerService.update(context)
            // The guest may have written files; measure the final size.
            Virtola.monitor(context).refreshDisk(id)
            entry.ended.countDown()
        }.apply { name = "machine-$id" }.start()
    }

    /** Closes what a machine opened, the last first; one failing does not keep the others open. */
    private fun closeAll(opened: List<java.io.Closeable>) {
        for (c in opened.asReversed()) {
            runCatching { c.close() }.onFailure { android.util.Log.w(TAG, "Cannot close $c", it) }
        }
    }

    /**
     * Stops the machine: SIGTERM to all guest processes so services can shut
     * down cleanly (proot exits once its tracees are gone), then SIGKILL for
     * whatever is left. proot itself ignores SIGTERM, and on Android
     * Process.destroyForcibly() does not send SIGKILL.
     */
    fun stop(id: String) {
        val entry = running[id] ?: return
        entry.stopRequested = true
        // The last picture of the desktop stays in the machine list.
        if (!entry.locked) runCatching { capturePreview(id, entry.session) }
        val root = processId(entry.process)
        if (root == null) {
            entry.process.destroy()
        } else {
            guestProcesses(root).forEach { signal(it, OsConstants.SIGTERM) }
            if (!entry.process.waitFor(5, TimeUnit.SECONDS)) {
                (guestProcesses(root) + root).forEach { signal(it, OsConstants.SIGKILL) }
            }
        }
        // Until the home folder is encrypted again, the machine is stopping.
        entry.ended.await(10, TimeUnit.MINUTES)
    }

    // --- Encrypted home (see HomeVault) -------------------------------------

    fun isEncrypted(id: String) = HomeVault.exists(machineDir(id))
    fun hasDeviceKey(id: String) = HomeVault.hasDeviceKey(machineDir(id))

    /** Encrypts the home of a stopped machine; see HomeVault.create. */
    @Synchronized
    fun encryptHome(id: String, password: String, deviceAuth: Boolean) {
        MachineInstaller.validateId(id)
        check(!isRunning(id)) { "Stop the machine first." }
        DesktopPreview.saved(machineDir(id)).delete()
        HomeVault.create(id, machineDir(id), runtime.rootfsDir(id), password, deviceAuth)
    }

    /** Decrypts the home of a stopped machine for good. */
    @Synchronized
    fun decryptHome(id: String, password: String?) {
        MachineInstaller.validateId(id)
        check(!isRunning(id)) { "Stop the machine first." }
        val key = homeKey(id, password)
        HomeVault.remove(id, machineDir(id), runtime.rootfsDir(id), key)
    }

    /** Sets a new password for the encrypted home; see HomeVault.changePassword. */
    fun changeHomePassword(id: String, password: String?, newPassword: String, deviceAuth: Boolean) {
        MachineInstaller.validateId(id)
        HomeVault.changePassword(id, machineDir(id), homeKey(id, password), newPassword, deviceAuth)
    }

    /**
     * Throws unless [password] (or, if null, the recent unlock) opens the
     * home. The key is kept for a minute, for the start that usually follows;
     * deriving it from a password takes seconds.
     */
    fun checkHomeKey(id: String, password: String?) {
        checkedKeys[id] = HomeVault.privateKey(id, machineDir(id), password) to android.os.SystemClock.elapsedRealtime()
    }

    private val checkedKeys = ConcurrentHashMap<String, Pair<java.security.PrivateKey, Long>>()

    private fun homeKey(id: String, password: String?): java.security.PrivateKey {
        checkedKeys.remove(id)?.let { (key, at) ->
            if (android.os.SystemClock.elapsedRealtime() - at < 60_000) return key
        }
        return HomeVault.privateKey(id, machineDir(id), password)
    }

    fun stopAll() = runningIds().forEach { stop(it) }

    /**
     * Binds the phone's shared storage to [SHARED_STORAGE_GUEST], with a
     * "~/Android" link for the desktop user, and lists it in /etc/fstab so
     * that file managers show it as a drive. Empty without "All files
     * access": the folder would be unreadable.
     */
    private fun sharedStorageBinds(id: String, share: Boolean): List<ContainerRuntime.Bind> {
        val storage = android.os.Environment.getExternalStorageDirectory()
        val allowed = android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R ||
            android.os.Environment.isExternalStorageManager()
        val shared = share && allowed && storage.canRead()
        val rootfs = runtime.rootfsDir(id)
        runCatching { showSharedStorageDrive(rootfs, if (shared) storage.path else null) }
        if (!shared) return emptyList()

        File(rootfs, SHARED_STORAGE_GUEST.removePrefix("/")).mkdirs()
        val home = File(rootfs, "home/${MachineInstaller.DESKTOP_USER}")
        if (home.isDirectory) {
            runCatching {
                val link = File(home, "Android")
                // Never replace a real folder the user created there.
                if (!link.exists() && !java.nio.file.Files.isSymbolicLink(link.toPath())) {
                    Os.symlink(SHARED_STORAGE_GUEST, link.path)
                }
                // Earlier versions added a bookmark, which the drive replaces.
                val bookmarks = File(home, ".config/gtk-3.0/bookmarks")
                if (bookmarks.exists()) {
                    val lines = bookmarks.readLines()
                    val kept = lines.filter { it != "file://$SHARED_STORAGE_GUEST Android" }
                    if (kept.size != lines.size) {
                        bookmarks.writeText(kept.joinToString("\n", postfix = if (kept.isEmpty()) "" else "\n"))
                    }
                }
            }
        }
        return listOf(ContainerRuntime.Bind(storage.path, SHARED_STORAGE_GUEST))
    }

    /**
     * Adds or removes the /etc/fstab line that makes GIO (Nemo, the panel)
     * show the shared storage, bound from [source], as a drive named
     * "Android"; null removes it. Nothing mounts from it: proot binds the
     * folder. GIO ignores lines with the option "bind", hence type "none"
     * without it.
     */
    private fun showSharedStorageDrive(rootfs: File, source: String?) {
        val fstab = File(rootfs, "etc/fstab")
        if (!fstab.parentFile!!.isDirectory) return
        val lines = if (fstab.exists()) fstab.readLines() else emptyList()
        val kept = lines.filter { it.trim().split(Regex("\\s+")).getOrNull(1) != SHARED_STORAGE_GUEST }
        val line = "$source $SHARED_STORAGE_GUEST none x-gvfs-show,x-gvfs-name=Android 0 0"
        val wanted = if (source != null) kept + line else kept
        if (wanted != lines) fstab.writeText(wanted.joinToString("\n", postfix = "\n"))
    }

    /** proot and all guest processes of a running machine, or empty. */
    fun processIds(id: String): List<Int> {
        val root = running[id]?.process?.let(::processId) ?: return emptyList()
        return listOf(root) + guestProcesses(root)
    }

    /**
     * When the desktop session cannot start, cinnamon-session shows an error
     * screen and waits forever, so the machine would look running. Watch the
     * console for that and stop the machine with an error instead.
     */
    private fun watchForSessionFailure(id: String, entry: Running, log: File) = Thread {
        var offset = log.length()
        while (running[id] === entry) {
            Thread.sleep(2000)
            val length = log.length()
            if (length < offset) offset = 0 // trimmed
            if (length == offset) continue
            val chunk = runCatching {
                java.io.RandomAccessFile(log, "r").use { f ->
                    f.seek(offset)
                    ByteArray((length - offset).toInt().coerceAtMost(1 shl 20))
                        .also { f.readFully(it) }
                        .toString(Charsets.UTF_8)
                }
            }.getOrNull() ?: continue
            offset = length
            val line = chunk.lineSequence().firstOrNull { SESSION_FAILED in it } ?: continue
            entry.failure = "The desktop session failed to start: " +
                line.substringAfter(SESSION_FAILED).substringBefore(" Startup ID:").trim()
                    .ifEmpty { "see the console log" }
            stop(id)
            break
        }
    }.apply { name = "machine-$id-watch"; isDaemon = true }.start()

    private fun signal(pid: Int, sig: Int) {
        runCatching { Os.kill(pid, sig) }
    }

    /**
     * All guest processes of the proot process [root]: everything proot
     * traces, plus its descendants (a process that was just forked may not
     * be traced yet). Daemons that forked away are no longer below proot in
     * the process tree, but still traced by it.
     */
    private fun guestProcesses(root: Int): List<Int> {
        val parentOf = HashMap<Int, Int>()
        val traced = mutableListOf<Int>()
        // Guest processes run as this app; skipping the phone's other
        // processes by owner (one stat, no read) saves most of the work.
        val uid = android.os.Process.myUid()
        for (dir in File("/proc").listFiles().orEmpty()) {
            val pid = dir.name.toIntOrNull() ?: continue
            if (pid == root) continue
            if (runCatching { Os.stat(dir.path).st_uid }.getOrNull() != uid) continue
            val status = runCatching { File(dir, "status").readLines() }.getOrNull() ?: continue
            fun field(name: String) =
                status.firstOrNull { it.startsWith(name) }?.substringAfter(':')?.trim()?.toIntOrNull()
            field("PPid:")?.let { parentOf[pid] = it }
            if (field("TracerPid:") == root) traced += pid
        }
        return (traced + descendants(root, parentOf)).distinct()
    }

    /** All processes below [root] in the process tree. */
    private fun descendants(root: Int, parentOf: Map<Int, Int>): List<Int> {
        val children = parentOf.entries.groupBy({ it.value }, { it.key })
        val result = mutableListOf<Int>()
        val queue = ArrayDeque(listOf(root))
        while (queue.isNotEmpty()) {
            children[queue.removeFirst()].orEmpty().forEach {
                result += it
                queue += it
            }
        }
        return result
    }

    private fun emitStatus(
        id: String,
        running: Boolean,
        message: String? = null,
        session: Session? = null,
    ) {
        EventBus.emit(
            mapOf(
                "type" to "status",
                "id" to id,
                "running" to running,
                "message" to message,
                "session" to session?.toMap(),
            ),
        )
    }

    /** Lowest display number not used by a running machine. */
    private fun freeDisplay(): Int {
        val used = running.values.map { it.session.display }.toSet()
        return (1..99).first { it !in used }
    }


    /**
     * The boot script runs for as long as the machine is "running". Users may
     * edit it, so an existing one is never overwritten, except an unchanged
     * one from an older Virtola: that is replaced by the current one (from
     * provision.sh).
     */
    private fun ensureBootScript(rootfs: File) {
        val script = File(rootfs, BOOT_SCRIPT.removePrefix("/"))
        if (script.exists()) {
            val old = runCatching { sha256(script.readBytes()) }.getOrNull()
            if (old in PREVIOUS_BOOT_SCRIPTS) {
                currentBootScript()?.let { current ->
                    val tmp = File(script.parentFile, ".boot.sh.virtola-tmp")
                    tmp.writeText(current)
                    tmp.setExecutable(true, false)
                    if (!tmp.renameTo(script)) tmp.delete()
                }
            }
            return
        }
        script.parentFile?.mkdirs()
        script.writeText(
            """
            |#!/bin/sh
            |# Virtola boot script: runs while the machine is running.
            |# Start services here; the machine stops when this script exits.
            |echo "Virtola machine started"
            |exec sleep infinity
            |
            """.trimMargin(),
        )
    }

    /** The desktop boot script as provision.sh installs it now. */
    private fun currentBootScript(): String? = runCatching {
        val lines = context.assets.open("provision.sh").bufferedReader().readLines()
        val start = lines.indexOf("cat > $BOOT_SCRIPT <<'EOF'")
        val end = lines.subList(start + 1, lines.size).indexOf("EOF") + start + 1
        check(start >= 0 && end > start)
        lines.subList(start + 1, end).joinToString("\n", postfix = "\n")
    }.onFailure { android.util.Log.w(TAG, "No boot script in provision.sh", it) }.getOrNull()

    private fun sha256(bytes: ByteArray) = java.security.MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }

    /**
     * The X server can run outside the machine if its boot script knows to
     * leave it out (the desktop one; not a boot script the user changed).
     */
    private fun canRunNativeX(rootfs: File) = XServer.isAvailable(context) &&
        runCatching { "VIRTOLA_X_SERVER" in File(rootfs, BOOT_SCRIPT.removePrefix("/")).readText() }
            .getOrDefault(false)

    private fun trimLog(log: File) {
        if (log.length() > MAX_LOG_BYTES) {
            val tail = log.readBytes().takeLast(MAX_LOG_BYTES / 2).toByteArray()
            log.writeBytes(tail)
        }
    }

    /** Last output lines of the current run (after the latest start marker). */
    private fun lastLines(log: File): String = runCatching {
        log.readLines()
            .takeLastWhile { !it.startsWith(START_MARKER) }
            .filter { it.isNotBlank() }
            .takeLast(3)
            .joinToString(" | ")
    }.getOrDefault("")

    companion object {
        private const val TAG = "VirtolaRunner"
        /**
         * Firefox's sandboxes rely on seccomp and namespaces, which do not work
         * under proot: its content processes crash and pages stay blank. Passed
         * to the whole session (su keeps the environment).
         */
        private val FIREFOX_ENV = listOf(
            "CONTENT", "GMP", "RDD", "SOCKET_PROCESS", "UTILITY",
        ).associate { "MOZ_DISABLE_${it}_SANDBOX" to "1" }

        const val BOOT_SCRIPT = "/usr/local/lib/virtola/boot.sh"

        /** SHA-256 of desktop boot scripts older Virtola versions installed. */
        private val PREVIOUS_BOOT_SCRIPTS = setOf(
            "d5713cdce1b0e773d9d78c07b9a71980bc80d2596a08e9e2b89c2f77d8173cd7",
            "1e1dbe6136abedc993f66b80b8dfd1228bef102f7eace86d8c5e97ed07b630d8",
        )
        private const val SETTINGS_SCRIPT = "/usr/local/lib/virtola/apply-settings.sh"
        private const val START_MARKER = "--- start"

        /** Where the phone's shared storage appears inside machines. */
        const val SHARED_STORAGE_GUEST = "/mnt/android"
        private const val MAX_LOG_BYTES = 256 * 1024

        /** cinnamon-session's message when a required session part fails. */
        private const val SESSION_FAILED = "Unable to start session:"
    }
}
