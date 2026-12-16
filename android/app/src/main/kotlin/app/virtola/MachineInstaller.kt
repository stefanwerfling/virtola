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
 * Downloads and sets up container root filesystems. Work runs on background
 * threads; progress is reported through [listener].
 */
class MachineInstaller(
    private val context: Context,
    private val runtime: ContainerRuntime,
) {
    enum class Phase { DOWNLOADING, VERIFYING, EXTRACTING, CONFIGURING, DONE, ERROR }

    data class Progress(
        val machineId: String,
        val phase: Phase,
        /** 0..1 within the phase, or null if unknown. */
        val fraction: Double?,
        val message: String? = null,
    )

    private val running = ConcurrentHashMap.newKeySet<String>()

    fun machineDir(id: String) = File(context.filesDir, "machines/$id")
    private fun marker(id: String) = File(machineDir(id), ".installed")

    fun isInstalled(id: String) = marker(id).exists()
    fun isInstalling(id: String) = id in running

    fun installedIds(): List<String> =
        File(context.filesDir, "machines").listFiles()
            ?.filter { File(it, ".installed").exists() }
            ?.map { it.name }
            .orEmpty()

    /** Starts installing in the background. Returns false if already running. */
    fun install(id: String): Boolean {
        if (!running.add(id)) return false
        ContainerService.update(context)
        Thread {
            try {
                installBlocking(id)
                emit(Progress(id, Phase.DONE, 1.0))
            } catch (e: Exception) {
                emit(Progress(id, Phase.ERROR, null, e.message ?: e.javaClass.simpleName))
            } finally {
                running.remove(id)
                ContainerService.update(context)
            }
        }.apply { name = "install-$id" }.start()
        return true
    }

    /** Deletes all files of a machine. Never follows symlinks out of the rootfs. */
    fun delete(id: String) {
        require(id !in running) { "Machine is being installed" }
        deleteTree(machineDir(id).toPath())
    }

    private fun installBlocking(id: String) {
        validateId(id)
        val dir = machineDir(id)
        deleteTree(dir.toPath()) // leftovers of a failed attempt
        dir.mkdirs()

        val image = DebianImage.resolveLatest()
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
            if (result.exitCode != 0) {
                throw IOException("Extracting failed (${result.exitCode}): ${result.output.takeLast(500)}")
            }
        } finally {
            archive.delete()
        }

        emit(Progress(id, Phase.CONFIGURING, null))
        configure(runtime.rootfsDir(id))
        File(dir, "image.txt").writeText(image.rootfsUrl + "\n")
        marker(id).createNewFile()
    }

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

    private fun emit(p: Progress) {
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

    fun activeCount() = running.size

    companion object {
        private val ID_PATTERN = Regex("^[A-Za-z0-9_-]{1,64}$")

        fun validateId(id: String) = require(ID_PATTERN.matches(id)) { "Invalid machine id" }

        /** Recursive delete that removes symlinks themselves instead of following them. */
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

/** Debian images from linuxcontainers.org (built daily, with SHA256SUMS). */
data class DebianImage(val rootfsUrl: String, val sha256: String) {
    companion object {
        private const val BASE =
            "https://images.linuxcontainers.org/images/debian/trixie/arm64/default/"

        fun resolveLatest(): DebianImage {
            val builds = Regex("href=\"(\\d{8}_\\d{2}%3A\\d{2})/\"")
                .findAll(fetch(BASE))
                .map { it.groupValues[1] }
                .sorted()
                .toList()
            val build = builds.lastOrNull() ?: throw IOException("No Debian image found")
            val sums = fetch("$BASE$build/SHA256SUMS")
            val sha = sums.lineSequence()
                .map { it.trim().split(Regex("\\s+")) }
                .firstOrNull { it.size == 2 && it[1] == "rootfs.tar.xz" }
                ?.get(0) ?: throw IOException("No checksum for rootfs.tar.xz")
            return DebianImage("$BASE$build/rootfs.tar.xz", sha)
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
