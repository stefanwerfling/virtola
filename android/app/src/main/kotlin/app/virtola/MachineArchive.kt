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

    /**
     * What the import dialog shows: the settings, and the SHA-256 of their
     * bytes, which [import] must find again at the start of the file.
     */
    class Preview(val config: JSONObject, val digest: String)

    /** The settings at the start of an exported machine. */
    fun readConfig(context: Context, source: Uri): Preview {
        val input = context.contentResolver.openInputStream(source) ?: throw IOException("Cannot open the file")
        GZIPInputStream(input.buffered()).use { tar ->
            val data = readConfigEntry(tar)
            return Preview(parseConfig(data), digest(data))
        }
    }

    /** The settings' bytes, read as [copyChecked] reads them. */
    internal fun readConfigEntry(input: InputStream): ByteArray {
        val header = ByteArray(BLOCK)
        if (!readBlock(input, header)) throw IOException("Not a Virtola machine")
        return configEntry(header, input).copyOf(entrySize(header).toInt())
    }

    /**
     * Unpacks an exported machine into the empty [machineDir] with [unpack],
     * which feeds a tar stream to proot's tar; returns its settings. They
     * must be the bytes the preview showed ([configDigest], see [Preview]):
     * the file is read again here, and a document provider could hand out
     * something else the second time.
     */
    fun import(
        context: Context,
        source: Uri,
        configDigest: String,
        machineDir: File,
        unpack: (write: (OutputStream) -> Unit) -> ContainerRuntime.Result,
        onProgress: (Double) -> Unit,
    ): JSONObject {
        val size = context.contentResolver.query(source, arrayOf(OpenableColumns.SIZE), null, null, null)?.use {
            if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else -1L
        } ?: -1L
        var failure: Exception? = null
        var config: ByteArray? = null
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
                GZIPInputStream(counted, 1 shl 16).use { tar ->
                    copyChecked(tar, out, limit, acceptConfig = { data ->
                        if (digest(data) != configDigest) throw IOException("The file changed since it was opened")
                        config = data
                    })
                }
            } catch (e: Exception) {
                failure = e
                throw e
            }
        }
        failure?.let { throw IOException(it.message ?: "Cannot read the file", it) }
        if (!result.ok) throw IOException("Unpacking failed (${result.outcome}): ${result.output.takeLast(300)}")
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
        // The stream check lets exactly one settings entry through, so tar
        // wrote these bytes; compared all the same, as what the machine runs
        // with must be what the dialog showed.
        val shown = config ?: throw IOException("Not a Virtola machine")
        if (!configFile.readBytes().contentEquals(shown)) throw IOException("The file holds unexpected content: $CONFIG")
        relinkHostPaths(File(machineDir, "rootfs"))
        configFile.delete()
        return parseConfig(shown)
    }

    private fun parseConfig(data: ByteArray): JSONObject {
        val json = JSONObject(String(data, Charsets.UTF_8))
        if (json.optInt("format") != FORMAT) throw IOException("Made by another version of Virtola")
        return json
    }

    private fun digest(data: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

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
    //
    // toybox tar (0.8.13, toys/posix/tar.c) does the unpacking; what matters
    // is how it reads the stream, not what the tar formats say:
    // - A header whose name starts with a NUL is an empty block, whatever
    //   else it holds (no checksum, no size); the second in a row ends it.
    // - It takes a size of 0 for links (any entry with a link target, even a
    //   plain file's) and for everything but plain files, and reads no data
    //   for them, so a size there would hide the next entries in "data".
    // - A plain file with a link target is a hardlink; one whose name ends
    //   in "/" a folder.
    // - Of pax records it honours "path" and "GNU.sparse.name" (names),
    //   "GNU.sparse.realsize" (old sparse files), each also after "RHT.",
    //   and it skips any blanks between the length and the key; "linkpath"
    //   and "size" it ignores. Global headers and unknown types it skips.
    // - When it cannot make a file (its parent is a file, it is a folder
    //   with content, a name part is too long ...), it reports it and goes
    //   on without reading the file's data either.
    // - It refuses names that lead outside the target folder itself, even
    //   through symlinks, but not hardlink targets.
    // So the check below reads only what it is sure to read the same way:
    // sizes only on plain files, link targets only on links, pax names only
    // plainly spelled, no name twice, no file where a folder goes.

    /** What a name in the archive is; the check keeps track of every one. */
    private enum class Kind { FILE, FOLDER, SHUT_FOLDER, OTHER }

    /**
     * Copies a tar stream, refusing anything that could write outside the
     * machine: names outside the expected folders, paths through a symlink
     * the archive itself created (tar would follow it, wherever it points),
     * and hardlinks to files outside the archive. Symlinks themselves may
     * point anywhere; a Debian root filesystem is full of absolute ones, and
     * they are only followed inside the machine. Stops when the content gets
     * larger than [limit] bytes.
     *
     * The archive must start with the settings, as [readConfig] reads them;
     * they are handed to [acceptConfig] (which may refuse them) before
     * anything is written, and returned. [onEntry] gets every entry's name
     * as tar will use it.
     */
    internal fun copyChecked(
        input: InputStream,
        out: OutputStream,
        limit: Long = Long.MAX_VALUE,
        acceptConfig: (ByteArray) -> Unit = {},
        onEntry: (String) -> Unit = {},
    ): ByteArray {
        val header = ByteArray(BLOCK)
        val buf = ByteArray(1 shl 16)
        if (!readBlock(input, header)) throw IOException("Not a Virtola machine")
        val configData = configEntry(header, input)
        val config = configData.copyOf(entrySize(header).toInt())
        acceptConfig(config)
        out.write(header)
        out.write(configData)
        onEntry(headerName(header))
        val kinds = HashMap<String, Kind>()
        kinds[CONFIG] = Kind.FILE
        var nextName: String? = null
        var nextLink: String? = null
        var paxLink: String? = null
        var total = config.size.toLong()
        var empty = false
        while (readBlock(input, header)) {
            out.write(header)
            if (header[0] == 0.toByte()) {
                if (empty) break // end of archive; tar reads no further
                empty = true
                continue
            }
            empty = false
            if (!isHeader(header)) throw IOException("Bad archive: header")
            val type = header[156].toInt().toChar()
            val size = entrySize(header)
            val padded = (size + BLOCK - 1) / BLOCK * BLOCK
            when (type) {
                // GNU long name / link, and pax headers: small, read whole.
                'L', 'K', 'x', 'g' -> {
                    // tar skips larger ones unread.
                    if (size > 1 shl 20) throw IOException("Bad archive")
                    val data = ByteArray(padded.toInt()).also { readFully(input, it) }
                    out.write(data)
                    when (type) {
                        // tar ends these names at the first NUL.
                        'L' -> nextName = latin1(data, 0, size.toInt()).substringBefore('\u0000')
                        'K' -> nextLink = latin1(data, 0, size.toInt()).substringBefore('\u0000')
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
                '0', '\u0000', '1', '2', '3', '4', '5', '6' -> {
                    // tar reads these as numbers for every entry it unpacks
                    // and stops at one it can't ("bad header"), leaving the
                    // rest of the archive unpacked.
                    for ((from, len) in NUMBER_FIELDS) octal(header, from, len)
                    val raw = nextName ?: headerName(header)
                    // tar takes a link target from a GNU long link (even an
                    // empty one) or else the header, never from pax; a pax one
                    // is checked as well all the same.
                    val link = nextLink ?: field(header, 157, 100)
                    val longLink = nextLink != null
                    val otherLink = paxLink
                    nextName = null
                    nextLink = null
                    paxLink = null
                    val folder = type == '5'
                    val name = checkName(raw, folder)
                    val path = name.joinToString("/")
                    fun refuse(): Nothing = throw IOException("The file holds unexpected content: $raw (entry type $type)")
                    val isLink = type == '1' || type == '2'
                    if (isLink && link.isEmpty() || !isLink && (link.isNotEmpty() || longLink || otherLink != null)) refuse()
                    if (type != '0' && type != '\u0000' && size != 0L) refuse()
                    // The top-level entries themselves only as what they are: a
                    // link there (rootfs -> another machine's) would be followed.
                    if (name.size == 1 && (name[0] in TOP_FOLDERS) != folder) refuse()
                    if (name.size == 1 && !folder && type != '0' && type != '\u0000') refuse()
                    // The app reads and writes the vault's files itself, and
                    // would follow a link there.
                    if (name[0] == "vault" && !folder && type != '0' && type != '\u0000') refuse()
                    // Every folder on the way is one (or tar makes it one), and
                    // can be written to; a symlink from this archive there would
                    // lead the write elsewhere.
                    for (i in 1 until name.size) {
                        val parent = name.subList(0, i).joinToString("/")
                        when (kinds[parent]) {
                            null -> kinds[parent] = Kind.FOLDER
                            Kind.FOLDER -> {}
                            else -> refuse()
                        }
                    }
                    // Nothing twice, so the settings (and any file) are what
                    // the first entry says; only folders may come again.
                    val before = kinds[path]
                    if (before != null && !(folder && (before == Kind.FOLDER || before == Kind.SHUT_FOLDER))) {
                        if (path == CONFIG) throw IOException("The file holds the settings more than once")
                        refuse()
                    }
                    kinds[path] = when (type) {
                        '0', '\u0000' -> Kind.FILE
                        // tar sets the mode at once; whatever goes in later
                        // could fail to unpack, and its data be misread.
                        '5' -> if (entryMode(header) and 0b011_000_000 == 0b011_000_000) Kind.FOLDER else Kind.SHUT_FOLDER
                        else -> Kind.OTHER
                    }
                    if (type == '1') {
                        // Only to a file of this archive, unpacked before, and
                        // within the root filesystem: proot turns the target
                        // into a symlink, which the settings or the vault must
                        // not be.
                        for (target in listOfNotNull(link, otherLink)) {
                            val parts = checkName(target, false)
                            if (parts[0] != "rootfs" || kinds[parts.joinToString("/")] != Kind.FILE) refuse()
                        }
                    }
                    onEntry(raw)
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
        return config
    }

    /**
     * The settings entry that starts the archive, with its data (padded to
     * whole blocks) read from [input]: a plain file named [CONFIG], spelled
     * plainly in its header (no long name, prefix or link), so that the
     * preview and tar cannot take another entry for it.
     */
    private fun configEntry(header: ByteArray, input: InputStream): ByteArray {
        val plain = header[0] != 0.toByte() && isHeader(header) &&
            (header[156] == '0'.code.toByte() || header[156] == 0.toByte()) &&
            field(header, 157, 100).isEmpty() && field(header, 345, 155).isEmpty() &&
            field(header, 0, 100).let { it == CONFIG || it == "./$CONFIG" }
        if (!plain) throw IOException("Not a Virtola machine")
        for ((from, len) in NUMBER_FIELDS) octal(header, from, len) // as for every entry
        val size = entrySize(header)
        if (size > 1 shl 20) throw IOException("Not a Virtola machine")
        return ByteArray(((size + BLOCK - 1) / BLOCK * BLOCK).toInt()).also { readFully(input, it) }
    }

    /**
     * The records of a pax header: "<length> <key>=<value>\n", the length
     * counting the whole record (so a value may hold newlines). A later
     * record replaces an earlier one with the same key, as in tar. Keys
     * must be plain words that tar does not read differently (see above).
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
            val length = latin1(data, at, space - at).toInt()
            val end = at + length
            // tar gives up on records shorter than this, and the rest too.
            if (end > size || length < space + 1 - at + 4 || data[end - 1] != '\n'.code.toByte()) {
                throw IOException("Bad archive: pax header")
            }
            val record = latin1(data, space + 1, end - 1 - (space + 1))
            val eq = record.indexOf('=')
            val key = if (eq > 0) record.substring(0, eq) else ""
            if (!PAX_KEY.matches(key) || key.startsWith("RHT.") || key.startsWith("GNU.sparse.")) {
                throw IOException("Bad archive: pax header")
            }
            records[key] = record.substring(eq + 1)
            at = end
        }
        return records
    }

    private val PAX_KEY = Regex("[A-Za-z0-9][A-Za-z0-9._-]*")

    /**
     * Whether tar takes [h] for a header: "ustar" (tar would read one
     * without it by other rules, refused here) and the checksum, the
     * unsigned sum of the first 500 bytes with the checksum field as
     * spaces (Android's toybox is arm64, where char is unsigned).
     */
    private fun isHeader(h: ByteArray): Boolean {
        if (latin1(h, 257, 5) != "ustar") return false
        if (h[148] != '0'.code.toByte() && h[148] != ' '.code.toByte()) return false
        val text = latin1(h, 148, 8).trim('\u0000', ' ')
        if (text.isEmpty() || text.any { it !in '0'..'7' }) return false
        var sum = 0L
        for (i in 0 until 500) sum += if (i in 148 until 156) ' '.code else h[i].toInt() and 0xff
        return text.toLong(8) == sum
    }

    /**
     * The parts of an allowed entry name; throws for others. Spelled
     * plainly: an optional "./" at the start, a "/" at the end only for
     * [folder]s, and otherwise no empty, "." or ".." parts (tar fails
     * on "x/." and goes on misreading), none longer than a name may be.
     */
    private fun checkName(raw: String, folder: Boolean): List<String> {
        var name = raw.removePrefix("./")
        if (folder) name = name.removeSuffix("/")
        val parts = name.split('/')
        if (raw.length > MAX_NAME || '\u0000' in raw || parts[0] !in TOP_LEVEL ||
            parts.any { it.isEmpty() || it == "." || it == ".." || it.length > 255 }
        ) {
            throw IOException("The file holds unexpected content: $raw")
        }
        return parts
    }

    /** Longest name accepted, in bytes: well below PATH_MAX with the machine's folder in front. */
    private const val MAX_NAME = 3000

    /** Bytes as they are; names are compared byte by byte, like tar does. */
    private fun latin1(b: ByteArray, from: Int, len: Int) = String(b, from, len, Charsets.ISO_8859_1)

    private fun field(h: ByteArray, from: Int, len: Int) = latin1(h, from, len).substringBefore('\u0000')

    /** The name as tar glues it: prefix, "/" unless the prefix ends in one, name. */
    private fun headerName(h: ByteArray): String {
        val prefix = field(h, 345, 155)
        val name = field(h, 0, 100)
        return if (prefix.isEmpty() || prefix.endsWith("/")) prefix + name else "$prefix/$name"
    }

    private fun entryMode(h: ByteArray): Int = octal(h, 100, 8).toInt()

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
        return octal(h, 124, 12) // at most 12 digits: below 2^36
    }

    /**
     * An octal field as tar reads it (blanks, digits, then the end), and
     * nothing but NULs and blanks after: tar reads "\u0000 17" as 0, not 15.
     */
    private fun octal(h: ByteArray, from: Int, len: Int): Long {
        var i = from
        val end = from + len
        while (i < end && h[i] == ' '.code.toByte()) i++
        var v = 0L
        while (i < end && h[i] in '0'.code.toByte()..'7'.code.toByte()) {
            v = v * 8 + (h[i] - '0'.code.toByte())
            i++
        }
        while (i < end) {
            if (h[i] != 0.toByte() && h[i] != ' '.code.toByte()) throw IOException("Bad archive: number")
            i++
        }
        return v
    }

    /** Mode, uid, gid, mtime and the device numbers: (offset, length). */
    private val NUMBER_FIELDS = listOf(100 to 8, 108 to 8, 116 to 8, 136 to 12, 329 to 8, 337 to 8)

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
