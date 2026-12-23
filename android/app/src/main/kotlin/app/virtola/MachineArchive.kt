package app.virtola

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import org.json.JSONObject
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.zip.Deflater
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * A machine as one file (.tar.gz), to keep it safe outside the phone or move
 * it to another one; Android's own backups leave machines out.
 *
 * The archive starts with [CONFIG] (the machine's settings, as the app saves
 * them), then the root filesystem and, for an encrypted home, its vault.
 * Exports are taken from stopped machines only, so an encrypted home stays
 * encrypted in the file. The Keystore key for fingerprint unlocking cannot
 * leave the phone; imported homes open with their password.
 *
 * Android's tar (toybox) packs and unpacks; on import it runs under proot,
 * like setting up a machine, and every entry is checked first: only the
 * expected top-level names, no absolute paths, no "..". The check reads the
 * stream the way that tar does (toybox 0.8.13, tried on a phone) and refuses
 * whatever the two could read differently.
 */
object MachineArchive {
    const val CONFIG = "virtola-machine.json"
    const val FORMAT = 1
    private val TOP_LEVEL = setOf(CONFIG, "image.txt", "rootfs", "vault")
    /** The top-level names that are folders; the others are plain files. */
    private val TOP_FOLDERS = setOf("rootfs", "vault")
    private const val BLOCK = 512
    /** Free space left on the phone after an import. */
    private const val SPACE_RESERVE = 512L * 1024 * 1024

    /** Packs the stopped machine in [machineDir] with its [config] into [out]. */
    fun export(machineDir: File, config: JSONObject, out: OutputStream, onProgress: (Double) -> Unit) {
        val configFile = File(machineDir, CONFIG)
        configFile.writeText(config.toString(2))
        try {
            val names = listOf(CONFIG, "image.txt", "rootfs", "vault").filter { File(machineDir, it).exists() }
            val total = names.sumOf { sizeOf(File(machineDir, it).toPath()) }.coerceAtLeast(1)
            val process = ProcessBuilder(
                listOf("/system/bin/tar", "-cf", "-", "-C", machineDir.path) +
                    // Leftovers of the last run: sockets, locks, temporary files.
                    listOf("--exclude=rootfs/tmp/*", "--exclude=rootfs/run/*") +
                    names,
            ).start()
            val errors = StringBuilder()
            val errorReader = Thread {
                process.errorStream.bufferedReader().forEachLine { synchronized(errors) { errors.appendLine(it) } }
            }.apply { start() }
            var done = 0L
            var lastReport = 0L
            try {
                val gzip = object : GZIPOutputStream(out, 1 shl 20) {
                    init { def.setLevel(Deflater.BEST_SPEED) }
                }
                process.inputStream.use { input ->
                    val buf = ByteArray(1 shl 20)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        gzip.write(buf, 0, n)
                        done += n
                        val now = System.currentTimeMillis()
                        if (now - lastReport > 300) {
                            lastReport = now
                            onProgress((done.toDouble() / total).coerceAtMost(0.99))
                        }
                    }
                }
                gzip.finish()
                out.flush()
            } catch (e: IOException) {
                process.destroy()
                throw e
            }
            val exitCode = process.waitFor()
            errorReader.join(5000)
            val messages = synchronized(errors) { errors.lines() }.filter { it.isNotBlank() }
            // Sockets and pipes cannot be packed and are not missed, though tar
            // fails for them ("had errors"). Any other message, or a failure
            // that none of these explains, means the file is not whole.
            val skipped = messages.filter { "unknown file type '140000'" in it || "unknown file type '010000'" in it }
            val serious = messages.filter { it !in skipped && "had errors" !in it }
            if (serious.isNotEmpty() || (exitCode != 0 && skipped.isEmpty())) {
                val detail = serious.take(3).joinToString("; ").ifEmpty { "exit code $exitCode" }
                throw IOException("Packing failed: $detail")
            }
        } finally {
            configFile.delete()
        }
    }

    /** The settings at the start of an exported machine. */
    fun readConfig(context: Context, source: Uri): JSONObject {
        val input = context.contentResolver.openInputStream(source) ?: throw IOException("Cannot open the file")
        GZIPInputStream(input.buffered()).use { tar ->
            val header = ByteArray(BLOCK)
            if (!readBlock(tar, header)) throw IOException("Not a Virtola machine")
            val name = entryName(header)
            if (name.removePrefix("./") != CONFIG) throw IOException("Not a Virtola machine")
            val size = entrySize(header)
            if (size > 1 shl 20) throw IOException("Not a Virtola machine")
            val data = ByteArray(size.toInt()).also { readFully(tar, it) }
            val json = JSONObject(String(data, Charsets.UTF_8))
            if (json.optInt("format") != FORMAT) throw IOException("Made by another version of Virtola")
            return json
        }
    }

    /**
     * Unpacks an exported machine into the empty [machineDir] with [unpack],
     * which feeds a tar stream to proot's tar; returns its settings.
     */
    fun import(
        context: Context,
        source: Uri,
        machineDir: File,
        unpack: (write: (OutputStream) -> Unit) -> ContainerRuntime.Result,
        onProgress: (Double) -> Unit,
    ): JSONObject {
        val size = context.contentResolver.query(source, arrayOf(OpenableColumns.SIZE), null, null, null)?.use {
            if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else -1L
        } ?: -1L
        var failure: Exception? = null
        val result = unpack { out ->
            try {
                val input = context.contentResolver.openInputStream(source) ?: throw IOException("Cannot open the file")
                var lastReport = 0L
                val counted = CountingInputStream(input.buffered(1 shl 20)) { read ->
                    val now = System.currentTimeMillis()
                    if (size > 0 && now - lastReport > 300) {
                        lastReport = now
                        onProgress((read.toDouble() / size).coerceAtMost(0.99))
                    }
                }
                // Leave room on the phone: a crafted file could unpack to far
                // more than its own size.
                val limit = (machineDir.parentFile ?: machineDir).usableSpace - SPACE_RESERVE
                GZIPInputStream(counted, 1 shl 16).use { copyChecked(it, out, limit) }
            } catch (e: Exception) {
                failure = e
                throw e
            }
        }
        failure?.let { throw IOException(it.message ?: "Cannot read the file", it) }
        if (result.exitCode != 0) throw IOException("Unpacking failed (${result.exitCode}): ${result.output.takeLast(300)}")
        val configFile = File(machineDir, CONFIG)
        // Checked without following links, though the stream check already
        // allows nothing else here: a link could lend another machine's files.
        fun folder(name: String) = Files.isDirectory(File(machineDir, name).toPath(), LinkOption.NOFOLLOW_LINKS)
        fun plain(name: String) = Files.isRegularFile(File(machineDir, name).toPath(), LinkOption.NOFOLLOW_LINKS)
        if (!plain(CONFIG) || !folder("rootfs") || !folder("rootfs/usr")) {
            throw IOException("The file holds no complete machine")
        }
        for (name in TOP_LEVEL - CONFIG) {
            val exists = Files.exists(File(machineDir, name).toPath(), LinkOption.NOFOLLOW_LINKS)
            if (exists && !(if (name in TOP_FOLDERS) folder(name) else plain(name))) {
                throw IOException("The file holds unexpected content: $name")
            }
        }
        relinkHostPaths(File(machineDir, "rootfs"))
        return JSONObject(configFile.readText()).also { configFile.delete() }
    }

    /**
     * proot's --link2symlink turns hardlinks (perl, for one) into symlinks
     * with absolute host paths, which name the machine's old folder; they are
     * pointed at the new one. proot resolves its root to the real path
     * (/data/data/..., not /data/user/0/...) and only knows links under it.
     */
    private fun relinkHostPaths(rootfs: File) {
        val newPrefix = rootfs.canonicalPath + "/"
        Files.walkFileTree(rootfs.toPath(), object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (attrs.isSymbolicLink) {
                    val target = Files.readSymbolicLink(file).toString()
                    val match = HOST_ROOTFS.find(target)
                    if (match != null && !target.startsWith(newPrefix)) {
                        Files.delete(file)
                        Files.createSymbolicLink(file, java.nio.file.Paths.get(newPrefix + target.substring(match.range.last + 1)))
                    }
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: IOException) = FileVisitResult.CONTINUE
        })
    }

    private val HOST_ROOTFS = Regex("^/data/(data|user/\\d+)/app\\.virtola/files/machines/[A-Za-z0-9_-]+/rootfs/")

    // --- Checking the tar stream -------------------------------------------

    /**
     * Copies a tar stream, refusing anything that could write outside the
     * machine: names outside the expected folders, paths through a symlink
     * the archive itself created (tar would follow it, wherever it points),
     * and hardlinks to files outside the archive. Symlinks themselves may
     * point anywhere; a Debian root filesystem is full of absolute ones, and
     * they are only followed inside the machine. Stops when the content gets
     * larger than [limit] bytes.
     */
    internal fun copyChecked(input: InputStream, out: OutputStream, limit: Long = Long.MAX_VALUE) {
        val header = ByteArray(BLOCK)
        val buf = ByteArray(1 shl 16)
        var nextName: String? = null
        var nextLink: String? = null
        var paxLink: String? = null
        val symlinks = HashSet<String>()
        var total = 0L
        while (readBlock(input, header)) {
            out.write(header)
            if (header.all { it == 0.toByte() }) continue // end of archive (and padding)
            if (!checksumMatches(header)) throw IOException("Bad archive: header checksum")
            val type = header[156].toInt().toChar()
            val size = entrySize(header)
            val padded = (size + BLOCK - 1) / BLOCK * BLOCK
            when (type) {
                // GNU long name / link, and pax headers: small, read whole.
                'L', 'K', 'x', 'g' -> {
                    if (padded > 1 shl 20) throw IOException("Bad archive")
                    val data = ByteArray(padded.toInt()).also { readFully(input, it) }
                    out.write(data)
                    when (type) {
                        // tar ends these names at the first NUL.
                        'L' -> nextName = String(data, 0, size.toInt(), Charsets.UTF_8).substringBefore('\u0000')
                        'K' -> nextLink = String(data, 0, size.toInt(), Charsets.UTF_8).substringBefore('\u0000')
                        else -> {
                            val records = paxRecords(data, size.toInt())
                            // tar ignores a pax size (and global headers): honoured
                            // by another reader, it would frame the stream otherwise.
                            if ("size" in records || (type == 'g' && records.keys.any { it == "path" || it == "linkpath" })) {
                                throw IOException("Bad archive: unsupported pax header")
                            }
                            if (type == 'x') {
                                records["path"]?.let { nextName = it }
                                records["linkpath"]?.let { paxLink = it }
                            }
                        }
                    }
                }
                in ENTRY_TYPES -> {
                    val name = checkName(nextName ?: entryName(header))
                    // The top-level entries themselves only as what they are: a
                    // link there (rootfs -> another machine's) would be followed.
                    if (name.size == 1) {
                        val folder = name[0] in TOP_FOLDERS
                        if (folder && type != '5' || !folder && type != '0' && type != '\u0000') {
                            throw IOException("The file holds unexpected content: ${name[0]} (entry type $type)")
                        }
                    }
                    // tar takes a link target from a GNU long link or the header,
                    // never from pax; a pax one is checked as well all the same.
                    val links = listOfNotNull(nextLink ?: field(header, 157, 100), paxLink)
                    nextName = null
                    nextLink = null
                    paxLink = null
                    // A parent folder (or the entry itself) that is a symlink
                    // from this archive would lead the write elsewhere.
                    if ((1..name.size).any { name.subList(0, it).joinToString("/") in symlinks }) {
                        throw IOException("The file holds unexpected content: ${name.joinToString("/")}")
                    }
                    when (type) {
                        '2' -> symlinks += name.joinToString("/")
                        '1' -> for (link in links) {
                            val target = checkName(link)
                            if ((1..target.size).any { target.subList(0, it).joinToString("/") in symlinks }) {
                                throw IOException("The file holds unexpected content: $link")
                            }
                        }
                    }
                    total += size
                    if (total > limit) throw IOException("The machine in the file is too large for the free space")
                    var left = padded
                    while (left > 0) {
                        val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                        if (n < 0) throw EOFException("The file ends too early")
                        out.write(buf, 0, n)
                        left -= n
                    }
                }
                // Sparse files and the like: tar may read more blocks than
                // the size says, so the rest of the stream would be misread.
                else -> throw IOException("The file holds unexpected content: entry type $type")
            }
        }
        out.flush()
    }

    /** Files, links, devices, fifos and folders; the stream holds exactly [entrySize] bytes for them. */
    private val ENTRY_TYPES = setOf('0', '\u0000', '1', '2', '3', '4', '5', '6', '7')

    /**
     * The records of a pax header: "<length> <key>=<value>\n", the length
     * counting the whole record (so a value may hold newlines). A later
     * record replaces an earlier one with the same key, as in tar.
     */
    private fun paxRecords(data: ByteArray, size: Int): Map<String, String> {
        val records = HashMap<String, String>()
        var at = 0
        while (at < size) {
            var space = at
            while (space < size && data[space] in '0'.code.toByte()..'9'.code.toByte()) space++
            if (space == at || space >= size || data[space] != ' '.code.toByte() || space - at > 7) {
                throw IOException("Bad archive: pax header")
            }
            val length = String(data, at, space - at, Charsets.US_ASCII).toInt()
            val end = at + length
            if (end > size || end <= space + 1 || data[end - 1] != '\n'.code.toByte()) {
                throw IOException("Bad archive: pax header")
            }
            val record = String(data, space + 1, end - 1 - (space + 1), Charsets.UTF_8)
            val eq = record.indexOf('=')
            if (eq <= 0) throw IOException("Bad archive: pax header")
            records[record.substring(0, eq)] = record.substring(eq + 1)
            at = end
        }
        return records
    }

    /** The header checksum: its bytes summed with the checksum field as spaces (unsigned, or signed by old tars). */
    private fun checksumMatches(h: ByteArray): Boolean {
        val text = String(h, 148, 8, Charsets.US_ASCII).trim('\u0000', ' ')
        if (text.isEmpty() || text.any { it !in '0'..'7' }) return false
        val stored = text.toLong(8)
        var unsigned = 0L
        var signed = 0L
        for (i in h.indices) {
            val b = if (i in 148 until 156) ' '.code else h[i].toInt()
            unsigned += b and 0xff
            signed += b
        }
        return stored == unsigned || stored == signed
    }

    /** The parts of an allowed entry name ("." parts dropped); throws for others. */
    private fun checkName(raw: String): List<String> {
        val name = raw.removePrefix("./")
        val parts = name.split('/').filter { it.isNotEmpty() && it != "." }
        if (name.startsWith("/") || ".." in parts || parts.firstOrNull() !in TOP_LEVEL || '\u0000' in name) {
            throw IOException("The file holds unexpected content: $raw")
        }
        return parts
    }

    private fun field(h: ByteArray, from: Int, len: Int) =
        String(h, from, len, Charsets.UTF_8).substringBefore('\u0000')

    private fun entryName(h: ByteArray): String {
        val name = field(h, 0, 100)
        val ustar = String(h, 257, 5, Charsets.US_ASCII) == "ustar"
        val prefix = if (ustar) field(h, 345, 155) else ""
        return if (prefix.isEmpty()) name else "$prefix/$name"
    }

    /**
     * Size field: octal, or base-256 for files of 8 GB and more. Anything
     * else (signs, negative base-256, sizes past [MAX_ENTRY]) is refused, as
     * by tar, so the sum of sizes cannot overflow either.
     */
    private fun entrySize(h: ByteArray): Long {
        val first = h[124].toInt() and 0xff
        if (first and 0x80 != 0) {
            if (first != 0x80) throw IOException("Bad archive: size")
            var v = 0L
            for (i in 125 until 136) {
                if (v > MAX_ENTRY shr 8) throw IOException("Bad archive: size")
                v = (v shl 8) or (h[i].toLong() and 0xff)
            }
            if (v > MAX_ENTRY) throw IOException("Bad archive: size")
            return v
        }
        val text = String(h, 124, 12, Charsets.US_ASCII).trim('\u0000', ' ')
        if (text.any { it !in '0'..'7' }) throw IOException("Bad archive: size")
        return if (text.isEmpty()) 0 else text.toLong(8) // at most 12 digits: below 2^36
    }

    /** Largest single file accepted: 1 TB, far beyond any phone. */
    private const val MAX_ENTRY = 1L shl 40

    private fun readBlock(input: InputStream, block: ByteArray): Boolean {
        var n = 0
        while (n < block.size) {
            val r = input.read(block, n, block.size - n)
            if (r < 0) {
                if (n == 0) return false
                throw EOFException("The file ends too early")
            }
            n += r
        }
        return true
    }

    private fun readFully(input: InputStream, data: ByteArray) {
        if (!readBlock(input, data) && data.isNotEmpty()) throw EOFException("The file ends too early")
    }

    private fun sizeOf(root: Path): Long {
        var total = 0L
        if (!Files.isDirectory(root)) return Files.size(root)
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                total += if (attrs.isRegularFile) attrs.size() + BLOCK else BLOCK.toLong()
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: IOException) = FileVisitResult.CONTINUE
        })
        return total
    }
}
