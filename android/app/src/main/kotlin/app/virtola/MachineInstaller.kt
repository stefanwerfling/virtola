package app.virtola

import android.content.Context
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermission
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Sets up container machines in two stages: the Debian root filesystem
 * (download, verify, extract) and the desktop (provision.sh inside the
 * container). Work runs on background threads; progress goes to [EventBus].
 */
class MachineInstaller(
    private val context: Context,
    private val runtime: ContainerRuntime,
) {
    enum class Phase { DOWNLOADING, VERIFYING, EXTRACTING, CONFIGURING, PROVISIONING, DONE, ERROR }

    data class Progress(
        val machineId: String,
        val phase: Phase,
        /** 0..1 within the phase, or null if unknown. */
        val fraction: Double?,
        val message: String? = null,
    )

    private val running = ConcurrentHashMap.newKeySet<String>()

    /** The template each running setup uses (machine id to template id). */
    private val usingTemplate = ConcurrentHashMap<String, String>()

    /** Whether a machine is being set up from template [id] now. */
    fun isInstallingWith(id: String) = usingTemplate.containsValue(id)

    fun machineDir(id: String) = File(context.filesDir, "machines/$id")

    /** The end of a machine's setup log (at most [maxBytes]), or null if there is none. */
    fun setupLog(id: String, maxBytes: Int = 64 * 1024): String? {
        val log = File(machineDir(id), "provision.log")
        if (!log.isFile) return null
        java.io.RandomAccessFile(log, "r").use { f ->
            val start = (f.length() - maxBytes).coerceAtLeast(0)
            val bytes = ByteArray((f.length() - start).toInt())
            f.seek(start)
            f.readFully(bytes)
            val text = String(bytes, Charsets.UTF_8)
            // Do not start in the middle of a line.
            return if (start > 0) text.substringAfter('\n') else text
        }
    }
    private fun installedMarker(id: String) = File(machineDir(id), ".installed")
    private fun rootfsMarker(id: String) = File(machineDir(id), ".rootfs")

    /**
     * Fully set up with its template's current version (older ones need
     * provisioning). A machine whose template is not on the phone (imported,
     * or its download deleted) counts as set up: it runs, it just cannot be
     * updated.
     */
    fun isInstalled(id: String) = runCatching {
        val version = installedMarker(id).readText().trim()
        val template = Templates.find(context, Templates.recorded(machineDir(id)))
        template == null || version == template.version
    }.getOrDefault(false)

    /** The template machine [id] is set up from. */
    fun templateOf(id: String): String = Templates.recorded(machineDir(id))

    /** The root filesystem is extracted (v1 machines only had ".installed"). */
    private fun isRootfsReady(id: String) = rootfsMarker(id).exists() || installedMarker(id).exists()

    fun isInstalling(id: String) = id in running

    fun installedIds(): List<String> =
        File(context.filesDir, "machines").listFiles()
            ?.map { it.name }
            ?.filter { isInstalled(it) }
            .orEmpty()

    /** Set up with an older setup version: setting it up again updates it. */
    fun outdatedIds(): List<String> =
        File(context.filesDir, "machines").listFiles()
            ?.map { it.name }
            ?.filter { installedMarker(it).exists() && !isInstalled(it) }
            .orEmpty()

    /**
     * Starts setting up machine [id] in the background; false if that runs
     * already. [locale] is Linux's language, null for the phone's.
     * [template] applies to a new machine only: one set up before keeps its
     * own.
     */
    fun install(id: String, locale: String? = null, template: String = Templates.DEFAULT): Boolean {
        Templates.validateId(template)
        if (!running.add(id)) return false
        ContainerService.update(context)
        Thread {
            try {
                usingTemplate[id] = template
                installBlocking(id, locale, template)
                emit(Progress(id, Phase.DONE, 1.0))
            } catch (e: Exception) {
                emit(Progress(id, Phase.ERROR, null, e.message ?: e.javaClass.simpleName))
            } finally {
                usingTemplate.remove(id)
                running.remove(id)
                ContainerService.update(context)
            }
        }.apply { name = "install-$id" }.start()
        return true
    }

    private val deleting = ConcurrentHashMap.newKeySet<String>()

    /** Whether the machine's files are being deleted (it must not start meanwhile). */
    fun isDeleting(id: String) = id in deleting

    /**
     * Deletes all files of a stopped machine. Never follows symlinks out of
     * the rootfs. Large machines take a while; until done, the machine
     * cannot be started, exported or deleted again.
     */
    fun delete(id: String) {
        require(id !in running) { "Machine is being installed" }
        val runner = Virtola.runner(context)
        // Under the runner's lock (MachineRunner.start holds it): a start has
        // either finished, and is seen here, or comes later and sees this.
        synchronized(runner) {
            check(!runner.isRunning(id)) { "Stop the machine first." }
            check(id !in exporting) { "The machine is being exported." }
            check(deleting.add(id)) { "The machine is being deleted." }
        }
        try {
            deleteTree(machineDir(id).toPath())
        } finally {
            deleting.remove(id)
        }
    }

    private fun installBlocking(id: String, locale: String?, requested: String) {
        validateId(id)
        val dir = machineDir(id)
        val templateId = if (Templates.hasRecord(dir)) Templates.recorded(dir) else requested
        usingTemplate[id] = templateId
        val template = Templates.find(context, templateId)
            ?: throw IOException("The template \"$templateId\" is not on this phone; download it first.")
        if (!isRootfsReady(id)) installRootfs(id, template)
        Templates.record(dir, template.id)
        provision(id, locale, template)
        installedMarker(id).writeText(template.version + "\n")
    }

    private fun installRootfs(id: String, template: MachineTemplate) {
        val dir = machineDir(id)
        deleteTree(dir.toPath()) // leftovers of a failed attempt
        dir.mkdirs()

        val image = BaseImage.resolveLatest(template.baseImage)
        val archive = File(context.cacheDir, "rootfs-$id.tar.xz")
        try {
            download(id, image.rootfsUrl, archive, image.sha256)

            emit(Progress(id, Phase.EXTRACTING, 0.0))
            val total = archive.length().toDouble()
            var lastEmit = 0L
            val result = runtime.installRootfs(id, archive) { read ->
                val now = System.currentTimeMillis()
                if (now - lastEmit > 300) {
                    lastEmit = now
                    emit(Progress(id, Phase.EXTRACTING, read / total))
                }
            }
            if (!result.ok) {
                throw IOException("Extracting failed (${result.outcome}): ${result.output.takeLast(500)}")
            }
        } finally {
            archive.delete()
        }

        emit(Progress(id, Phase.CONFIGURING, null))
        configure(runtime.rootfsDir(id))
        File(dir, "image.txt").writeText(image.rootfsUrl + "\n")
        rootfsMarker(id).createNewFile()
    }

    /**
     * Runs provision.sh (from the APK assets) inside the container. Progress
     * comes from apt: "N newly installed" sets the total, every "Setting up"
     * line counts one package.
     */
    private fun provision(id: String, locale: String?, template: MachineTemplate) {
        emit(Progress(id, Phase.PROVISIONING, null, "Starting"))
        val script = File(runtime.rootfsDir(id), PROVISION_SCRIPT.removePrefix("/"))
        script.parentFile?.mkdirs()
        template.script(context).use { input ->
            script.outputStream().use { input.copyTo(it) }
        }

        var step = "Starting"
        var total = 0
        var done = 0
        var lastEmit = 0L
        val counts = Regex("([0-9]+) upgraded, ([0-9]+) newly installed")
        val log = File(machineDir(id), "provision.log")
        val result = log.bufferedWriter().use { writer ->
            runtime.exec(
                id,
                "exec /bin/sh $PROVISION_SCRIPT",
                timeoutMinutes = 120,
                env = mapOf(
                    "VIRTOLA_LOCALE" to (locale ?: androidLocale()),
                    "VIRTOLA_TZ" to java.util.TimeZone.getDefault().id,
                    "VIRTOLA_USER" to DESKTOP_USER,
                ),
            ) { line ->
                writer.appendLine(line)
                val isStep = line.startsWith("VIRTOLA_STEP ")
                val match = counts.find(line)
                when {
                    isStep -> {
                        step = line.removePrefix("VIRTOLA_STEP ")
                        total = 0
                        done = 0
                    }
                    match != null -> {
                        total = match.groupValues[1].toInt() + match.groupValues[2].toInt()
                        done = 0
                    }
                    line.startsWith("Setting up ") -> done++
                }
                val now = System.currentTimeMillis()
                if (now - lastEmit > 300 || isStep) {
                    lastEmit = now
                    // So the log the app shows (setupLog) keeps up.
                    writer.flush()
                    val fraction = if (total > 0) (done.toDouble() / total).coerceAtMost(1.0) else null
                    emit(Progress(id, Phase.PROVISIONING, fraction, step))
                }
            }
        }
        if (!result.ok) {
            val tail = result.output.lines().filter { it.isNotBlank() }.takeLast(3).joinToString(" | ")
            throw IOException("Desktop setup failed at \"$step\" (${result.outcome}): $tail")
        }
    }

    /** Android locale as a glibc locale name, e.g. de_DE.UTF-8. */

    private fun download(id: String, url: String, target: File, sha256: String) {
        emit(Progress(id, Phase.DOWNLOADING, 0.0))
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 60_000
        }
        try {
            if (conn.responseCode != 200) throw IOException("HTTP ${conn.responseCode} for $url")
            val length = conn.contentLengthLong
            val digest = MessageDigest.getInstance("SHA-256")
            var done = 0L
            var lastEmit = 0L
            conn.inputStream.use { input ->
                target.outputStream().use { out ->
                    val buf = ByteArray(1 shl 16)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        done += n
                        val now = System.currentTimeMillis()
                        if (now - lastEmit > 300) {
                            lastEmit = now
                            emit(Progress(id, Phase.DOWNLOADING, if (length > 0) done.toDouble() / length else null))
                        }
                    }
                }
            }
            emit(Progress(id, Phase.VERIFYING, null))
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            if (!actual.equals(sha256, ignoreCase = true)) {
                throw IOException("Checksum mismatch for downloaded image")
            }
        } finally {
            conn.disconnect()
        }
    }

    /** Fixes things a container image expects from systemd or a real host. */
    private fun configure(rootfs: File) {
        // resolv.conf is a symlink to systemd-resolved, which does not run here.
        val resolv = File(rootfs, "etc/resolv.conf").toPath()
        Files.deleteIfExists(resolv)
        Files.write(resolv, "nameserver 1.1.1.1\nnameserver 8.8.8.8\n".toByteArray())

        File(rootfs, "etc/hostname").writeText("virtola\n")
        File(rootfs, "etc/hosts").writeText(
            "127.0.0.1 localhost virtola\n::1 localhost ip6-localhost ip6-loopback\n",
        )
    }

    /** Latest progress of each running setup, for a machine list opened meanwhile. */
    private val latest = ConcurrentHashMap<String, Progress>()

    /** Sends the progress of running setups again (the list was reopened). */
    fun replayProgress() {
        latest.filterKeys { it in running }.values.forEach(::emit)
    }

    private fun emit(p: Progress) {
        if (p.phase == Phase.DONE || p.phase == Phase.ERROR) latest.remove(p.machineId) else latest[p.machineId] = p
        EventBus.emit(
            mapOf(
                "type" to "install",
                "id" to p.machineId,
                "phase" to p.phase.name.lowercase(),
                "fraction" to p.fraction,
                "message" to p.message,
            ),
        )
    }

    fun activeCount() = running.size + exporting.size

    // --- Export and import (see MachineArchive) -------------------------------

    private val exporting = ConcurrentHashMap.newKeySet<String>()

    fun isExporting(id: String) = id in exporting

    /** Packs the stopped machine with its [config] into [target], in the background. */
    fun export(id: String, config: org.json.JSONObject, target: android.net.Uri) {
        validateId(id)
        check(isInstalled(id)) { "The machine is not set up." }
        check(id !in running) { "The machine is being set up." }
        check(!Virtola.runner(context).isRunning(id)) { "Stop the machine first." }
        check(!HomeVault.exists(machineDir(id)) || HomeVault.isSealed(machineDir(id))) {
            "The home folder is not encrypted yet; start and stop the machine once."
        }
        synchronized(Virtola.runner(context)) {
            check(id !in deleting) { "The machine is being deleted." }
            check(exporting.add(id)) { "The machine is being exported." }
        }
        ContainerService.update(context)
        Thread {
            try {
                config.put("format", MachineArchive.FORMAT)
                    .put("setupVersion", installedMarker(id).readText().trim())
                    .put("template", templateOf(id))
                context.contentResolver.openOutputStream(target, "wt").use { out ->
                    MachineArchive.export(machineDir(id), config, out ?: throw IOException("Cannot write the file")) {
                        emitExport(id, "running", it)
                    }
                }
                emitExport(id, "done", 1.0)
            } catch (e: Exception) {
                runCatching { android.provider.DocumentsContract.deleteDocument(context.contentResolver, target) }
                emitExport(id, "error", null, e.message ?: e.javaClass.simpleName)
            } finally {
                exporting.remove(id)
                ContainerService.update(context)
            }
        }.apply { name = "export-$id" }.start()
    }

    /**
     * Unpacks an exported machine as the new machine [id], in the background;
     * progress arrives as install events. [configDigest] is the one of the
     * settings the import dialog showed (MachineArchive.Preview).
     */
    fun import(id: String, source: android.net.Uri, configDigest: String) {
        validateId(id)
        check(!machineDir(id).exists()) { "The machine exists already." }
        check(running.add(id)) { "The machine is being set up." }
        ContainerService.update(context)
        Thread {
            try {
                emit(Progress(id, Phase.EXTRACTING, 0.0))
                val dir = machineDir(id)
                val config = MachineArchive.import(context, source, configDigest, dir, { write -> runtime.unpack(dir, write) }) {
                    emit(Progress(id, Phase.EXTRACTING, it))
                }
                // Fingerprint unlocking stayed on the old phone.
                if (HomeVault.exists(dir)) HomeVault.forgetDeviceKey(dir)
                rootfsMarker(id).createNewFile()
                // Exports from before templates were all Linux Mint.
                val template = config.optString("template", Templates.DEFAULT)
                    .takeIf { runCatching { Templates.validateId(it) }.isSuccess } ?: Templates.DEFAULT
                Templates.record(dir, template)
                installedMarker(id).writeText(config.optString("setupVersion", SETUP_VERSION) + "\n")
                emit(Progress(id, Phase.DONE, 1.0))
            } catch (e: Exception) {
                runCatching { deleteTree(machineDir(id).toPath()) }
                emit(Progress(id, Phase.ERROR, null, e.message ?: e.javaClass.simpleName))
            } finally {
                running.remove(id)
                ContainerService.update(context)
            }
        }.apply { name = "import-$id" }.start()
    }

    private fun emitExport(id: String, state: String, fraction: Double?, message: String? = null) {
        EventBus.emit(mapOf("type" to "export", "id" to id, "state" to state, "fraction" to fraction, "message" to message))
    }

    companion object {
        /** The phone's language as a Linux locale, e.g. "de_DE.UTF-8". */
        fun androidLocale(): String {
            val l = java.util.Locale.getDefault()
            return if (l.country.isNotEmpty()) "${l.language}_${l.country}.UTF-8" else "en_US.UTF-8"
        }

        /** [locale] if it is a plain locale name like "de_DE.UTF-8", else null. */
        fun checkedLocale(locale: String?): String? =
            locale?.takeIf { Regex("[a-z]{2,3}_[A-Z]{2}\\.UTF-8").matches(it) }

        /** Bump when provisioning changes; older machines are set up again. */
        const val SETUP_VERSION = "8"
        const val DESKTOP_USER = "dev"
        private const val PROVISION_SCRIPT = "/usr/local/lib/virtola/provision.sh"
        private val ID_PATTERN = Regex("^[A-Za-z0-9_-]{1,64}$")

        fun validateId(id: String) = require(ID_PATTERN.matches(id)) { "Invalid machine id" }

        /**
         * [deleteTree] of [path] under [base], for folders a machine can
         * write to: if a folder on the way is a symlink (which a machine
         * may have put there, pointing anywhere, even at the phone's
         * storage), nothing is deleted, as the path would lead out of
         * [base].
         */
        fun deleteTreeUnder(base: File, path: String) {
            var at = base.toPath()
            val parts = path.split('/').filter { it.isNotEmpty() }
            require(parts.isNotEmpty() && parts.none { it == "." || it == ".." }) { "Invalid path: $path" }
            for (part in parts.dropLast(1)) {
                at = at.resolve(part)
                if (Files.isSymbolicLink(at)) return
                if (!Files.isDirectory(at, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return
            }
            deleteTree(base.toPath().resolve(parts.joinToString("/")))
        }

        /**
         * Recursive delete that removes symlinks themselves instead of
         * following them. Use this, never File.deleteRecursively, which
         * follows symlinks to folders and deletes what they point at.
         */
        fun deleteTree(root: Path) {
            if (!Files.exists(root, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return
            Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    // Extracted dirs may be read-only (e.g. 0555); make them deletable.
                    runCatching {
                        val perms = Files.getPosixFilePermissions(dir).toMutableSet()
                        perms += listOf(
                            PosixFilePermission.OWNER_READ,
                            PosixFilePermission.OWNER_WRITE,
                            PosixFilePermission.OWNER_EXECUTE,
                        )
                        Files.setPosixFilePermissions(dir, perms)
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.deleteIfExists(file)
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                    Files.deleteIfExists(file)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                    Files.deleteIfExists(dir)
                    return FileVisitResult.CONTINUE
                }
            })
        }
    }
}

/** Images from linuxcontainers.org (built daily, with SHA256SUMS). */
data class BaseImage(val rootfsUrl: String, val sha256: String) {
    companion object {
        private const val SERVER = "https://images.linuxcontainers.org/images/"
        private val NAME = Regex("[a-z0-9.-]+/[a-z0-9.-]+")

        fun validateName(name: String) = require(NAME.matches(name) && ".." !in name) { "Invalid base image" }

        /** The newest arm64 build of [name], "<distribution>/<release>". */
        fun resolveLatest(name: String): BaseImage {
            validateName(name)
            val base = "$SERVER$name/arm64/default/"
            val builds = Regex("href=\"(\\d{8}_\\d{2}%3A\\d{2})/\"")
                .findAll(fetch(base))
                .map { it.groupValues[1] }
                .sorted()
                .toList()
            val build = builds.lastOrNull() ?: throw IOException("No image of $name found")
            val sums = fetch("$base$build/SHA256SUMS")
            val sha = sums.lineSequence()
                .map { it.trim().split(Regex("\\s+")) }
                .firstOrNull { it.size == 2 && it[1] == "rootfs.tar.xz" }
                ?.get(0) ?: throw IOException("No checksum for rootfs.tar.xz")
            return BaseImage("$base$build/rootfs.tar.xz", sha)
        }

        private fun fetch(url: String): String {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 30_000
            }
            try {
                if (conn.responseCode != 200) throw IOException("HTTP ${conn.responseCode} for $url")
                return conn.inputStream.bufferedReader().readText()
            } finally {
                conn.disconnect()
            }
        }
    }
}

/** Counts bytes read, for progress reporting. */
class CountingInputStream(input: InputStream, private val onRead: (Long) -> Unit) :
    FilterInputStream(input) {
    private var count = 0L

    override fun read(): Int = super.read().also { if (it >= 0) onRead(++count) }

    override fun read(b: ByteArray, off: Int, len: Int): Int =
        super.read(b, off, len).also {
            if (it > 0) {
                count += it
                onRead(count)
            }
        }
}
