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
    private val context: Context,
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
        val outbox: android.os.FileObserver,
        val camera: java.io.Closeable,
        /** Hardware video decoding for the machine's VA-API driver. */
        val video: java.io.Closeable,
        val usb: java.io.Closeable,
        /** The way to the GPU; null when the machine draws on the CPU. */
        val gpu: GpuBridge.Gpu?,
        /** The X server outside the machine; null if the machine runs its own. */
        val xServer: XServer?,
        val serial: java.io.Closeable,
        /** Locked machines leave no pictures of their screen behind. */
        val locked: Boolean,
        /** The machine's name, for the notification. */
        val name: String,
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
            File(runtime.rootfsDir(id), NetworkBridge.GUEST_PATH.removePrefix("/")).mkdirs()
            val binds = (if (shareStorage) sharedStorageBinds(id) else emptyList()) +
                ContainerRuntime.Bind(BatteryBridge.directory(context).path, BatteryBridge.GUEST_PATH) +
                ContainerRuntime.Bind(NetworkBridge.directory(context).path, NetworkBridge.GUEST_PATH)
            val hardware = HardwareReport(context, runtime.rootfsDir(id))
            val gpu = if (useGpu) {
                GpuBridge.start(context, id, runtime.rootfsDir(id), hardware.part("gpu"))?.also { opened += it }
            } else {
                hardware.part("gpu").fallback = "turned off for the machine: OpenGL on the CPU"
                null
            }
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
            // DRI3: GPU pictures go to the X server without copying.
            if (gpu != null) hardware.part("gpu").measured.put("presentation", if (xServer != null) "dri3" else "copy")
            val serial = SerialBridge.start(context, id).also { opened += it }
            val process = runtime.startProcess(
                id,
                // Language and time zone first, if they changed (a few
                // seconds the first time a language is used).
                "/bin/sh $SETTINGS_SCRIPT; exec /bin/sh $BOOT_SCRIPT",
                log,
                binds = binds + serial.binds + gpu?.binds.orEmpty(),
                env = mapOf(
                    "VIRTOLA_DISPLAY" to session.display.toString(),
                    "VIRTOLA_WIDTH" to session.width.toString(),
                    "VIRTOLA_HEIGHT" to session.height.toString(),
                    "VIRTOLA_USER" to MachineInstaller.DESKTOP_USER,
                    "VIRTOLA_LOCALE" to (locale ?: MachineInstaller.androidLocale()),
                    // The time zone always follows the phone's.
                    "VIRTOLA_TZ" to java.util.TimeZone.getDefault().id,
                ) + FIREFOX_ENV + (gpu?.env(dri3 = xServer != null) ?: emptyMap()) + (if (xServer != null) XServer.BOOT_ENV else emptyMap()),
            ).also { started = it }
            val outbox = FileTransfer.watchOutbox(context, runtime.rootfsDir(id))
            opened += java.io.Closeable { outbox.stopWatching() }
            val camera = CameraBridge.start(context, id, runtime.rootfsDir(id)).also { opened += it }
            val video = VideoBridge.start(context, id, runtime.rootfsDir(id), hardware.part("video")).also { opened += it }
            // The machine's programs reach the VA-API driver only with Turnip
            // and the app's X server (GpuBridge's DRI3 environment).
            val vaApi = gpu != null && xServer != null && hardware.part("gpu").backend == "turnip"
            hardware.part("video").change {
                measured.put("va_api", vaApi)
                if (!vaApi) fallback = "VA-API not offered to the machine (needs Turnip and the app's X server): decoded in software"
            }
            hardware.publish()
            val usb = UsbBridge.start(context, id, runtime.rootfsDir(id)).also { opened += it }
            Running(process, session, outbox, camera, video, usb, gpu, xServer, serial, locked || encrypted, machineName) to log
        } catch (e: Exception) {
            started?.let { p ->
                processId(p)?.let { root -> (guestProcesses(root) + root).forEach { signal(it, OsConstants.SIGKILL) } }
                    ?: p.destroy()
                p.waitFor(5, TimeUnit.SECONDS)
            }
            opened.asReversed().forEach { runCatching { it.close() } }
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
        AudioBridge.start(context, id, runtime.rootfsDir(id)) { running[id] === entry }
        Virtola.monitor(context).start()

        Thread {
            val code = process.waitFor()
            running.remove(id, entry)
            entry.outbox.stopWatching()
            entry.camera.close()
            entry.video.close()
            entry.usb.close()
            entry.gpu?.close()
            entry.xServer?.close()
            entry.serial.close()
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
            emitStatus(id, running = false, message = message)
            ContainerService.update(context)
            // The guest may have written files; measure the final size.
            Virtola.monitor(context).refreshDisk(id)
            entry.ended.countDown()
        }.apply { name = "machine-$id" }.start()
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
     * Binds the phone's shared storage to [SHARED_STORAGE_GUEST] and adds a
     * "~/Android" link and file manager bookmark for the desktop user. Empty
     * without "All files access": the folder would be unreadable.
     */
    private fun sharedStorageBinds(id: String): List<ContainerRuntime.Bind> {
        val storage = android.os.Environment.getExternalStorageDirectory()
        val allowed = android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R ||
            android.os.Environment.isExternalStorageManager()
        if (!allowed || !storage.canRead()) return emptyList()

        val rootfs = runtime.rootfsDir(id)
        File(rootfs, SHARED_STORAGE_GUEST.removePrefix("/")).mkdirs()
        val home = File(rootfs, "home/${MachineInstaller.DESKTOP_USER}")
        if (home.isDirectory) {
            runCatching {
                val link = File(home, "Android")
                // Never replace a real folder the user created there.
                if (!link.exists() && !java.nio.file.Files.isSymbolicLink(link.toPath())) {
                    Os.symlink(SHARED_STORAGE_GUEST, link.path)
                }
                val bookmarks = File(home, ".config/gtk-3.0/bookmarks")
                val entry = "file://$SHARED_STORAGE_GUEST Android"
                bookmarks.parentFile?.mkdirs()
                val lines = if (bookmarks.exists()) bookmarks.readLines() else emptyList()
                if (lines.none { it.startsWith("file://$SHARED_STORAGE_GUEST") }) {
                    bookmarks.writeText((lines + entry).joinToString("\n", postfix = "\n"))
                }
            }
        }
        return listOf(ContainerRuntime.Bind(storage.path, SHARED_STORAGE_GUEST))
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
