package app.virtola

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * The checks on imported machine files (MachineArchive.copyChecked).
 *
 * With VIRTOLA_TOYBOX_TAR set to a toybox 0.8.13 tar built for this host
 * (ideally with -funsigned-char, as on arm64), the archives are also
 * unpacked by it (in VIRTOLA_TOYBOX_WORK), to see that it reads every
 * accepted one the same way. toybox then runs in a bubblewrap sandbox
 * (bwrap) in which only its own folder is writable: the archives are
 * hostile on purpose, and their links point out of that folder (one
 * emptied folders on the developer's PC before the sandbox). Without
 * bwrap that test is skipped.
 */
class MachineArchiveTest {

    private class Entry(
        val name: String,
        val type: Char = '0',
        val link: String = "",
        val data: ByteArray = ByteArray(0),
        /** The size the header claims, if not the data's. */
        val size: Int = data.size,
        val prefix: String = "",
        val mode: String = "0000755",
        val magic: String = "ustar\u000000",
        /** Raw size field, instead of [size]. */
        val sizeField: ByteArray? = null,
    )

    private fun header(e: Entry): ByteArray {
        val h = ByteArray(512)
        fun put(text: String, at: Int, len: Int) {
            val bytes = text.toByteArray(Charsets.ISO_8859_1)
            require(bytes.size <= len) { "too long: $text" }
            bytes.copyInto(h, at)
        }
        put(e.name, 0, 100)
        put(e.mode, 100, 8)
        put("0000000", 108, 8)
        put("0000000", 116, 8)
        e.sizeField?.copyInto(h, 124) ?: put("%011o".format(e.size), 124, 12)
        put("00000000000", 136, 12)
        h[156] = e.type.code.toByte()
        put(e.link, 157, 100)
        put(e.magic, 257, 8)
        put(e.prefix, 345, 155)
        return h.also(::sign)
    }

    /** Writes the header checksum (first 500 bytes summed, the field counted as spaces). */
    private fun sign(h: ByteArray) {
        " ".repeat(8).toByteArray().copyInto(h, 148)
        val sum = (0 until 500).sumOf { h[it].toInt() and 0xff }
        "%06o\u0000 ".format(sum).toByteArray().copyInto(h, 148)
    }

    private fun raw(vararg entries: Entry): ByteArray {
        val out = ByteArrayOutputStream()
        for (e in entries) {
            out.write(header(e))
            out.write(e.data)
            out.write(ByteArray((512 - e.data.size % 512) % 512))
        }
        return out.toByteArray()
    }

    private val configData = """{"format":1,"name":"Shown"}""".toByteArray()
    private val config = Entry("virtola-machine.json", data = configData)

    /** An archive starting with the settings, as every import must. */
    private fun tar(vararg entries: Entry) = raw(config, *entries) + ByteArray(1024)

    private fun pax(vararg pairs: Pair<String, String>, type: Char = 'x'): Entry =
        Entry("PaxHeader", type, data = pairs.joinToString("") { (k, v) -> record("$k=$v") }.toByteArray(Charsets.ISO_8859_1))

    /** A pax record: the length counts itself. */
    private fun record(body: String, sep: String = " "): String {
        val rest = "$sep$body\n"
        var len = rest.length + 1
        while ("$len$rest".length != len) len++
        return "$len$rest"
    }

    private fun longName(name: String, type: Char = 'L') = Entry("././@LongLink", type, data = name.toByteArray())

    private fun check(bytes: ByteArray, limit: Long = Long.MAX_VALUE, names: MutableList<String>? = null): ByteArray {
        val out = ByteArrayOutputStream()
        MachineArchive.copyChecked(ByteArrayInputStream(bytes), out, limit, onEntry = { names?.add(it) })
        return out.toByteArray()
    }

    private fun assertRefused(bytes: ByteArray, limit: Long = Long.MAX_VALUE) {
        assertThrows(IOException::class.java) { check(bytes, limit) }
        differential(bytes)
    }

    private fun assertAccepted(bytes: ByteArray): List<String> {
        val names = mutableListOf<String>()
        assertEquals(bytes.size, check(bytes, names = names).size)
        differential(bytes)
        return names
    }

    @Test
    fun `a normal machine passes unchanged`() {
        val names = assertAccepted(
            tar(
                Entry("rootfs/", '5'),
                Entry("rootfs/usr/bin/ls", data = ByteArray(1000)),
                // Debian is full of absolute symlinks; they stay inside the machine.
                Entry("rootfs/bin", '2', "usr/bin"),
                Entry("rootfs/etc/alternatives/vi", '2', "/usr/bin/vim.basic"),
                Entry("rootfs/usr/bin/perl5.40", data = "perl".toByteArray()),
                Entry("rootfs/usr/bin/perl", '1', "rootfs/usr/bin/perl5.40"),
                Entry("rootfs/dev/null", '3'),
                Entry("rootfs/run/fifo", '6'),
                Entry("vault/", '5'),
                Entry("vault/state", data = "sealed".toByteArray()),
                Entry("image.txt", data = "x".toByteArray()),
            ),
        )
        assertEquals("virtola-machine.json", names.first())
        assertEquals(12, names.size)
    }

    // --- The settings: what the preview shows is what the machine gets ------

    private fun configOf(bytes: ByteArray) = MachineArchive.readConfigEntry(ByteArrayInputStream(bytes))

    @Test
    fun `the preview and the import read the same settings`() {
        val bytes = tar(Entry("rootfs/", '5'))
        assertArrayEquals(configData, configOf(bytes))
        assertArrayEquals(configData, MachineArchive.copyChecked(ByteArrayInputStream(bytes), ByteArrayOutputStream()))
        val dotted = raw(Entry("./virtola-machine.json", data = configData)) + ByteArray(1024)
        assertArrayEquals(configOf(dotted), MachineArchive.copyChecked(ByteArrayInputStream(dotted), ByteArrayOutputStream()))
    }

    @Test
    fun `the settings only once`() {
        val other = """{"format":1,"name":"Used"}""".toByteArray()
        // tar would overwrite the settings the preview showed with these.
        assertRefused(tar(Entry("virtola-machine.json", data = other)))
        assertRefused(tar(Entry("rootfs/", '5'), Entry("./virtola-machine.json", data = other)))
        assertRefused(tar(longName("virtola-machine.json"), Entry("rootfs/x", data = other)))
        assertRefused(tar(pax("path" to "./virtola-machine.json"), Entry("rootfs/x", data = other)))
        assertRefused(tar(Entry("virtola-machine.json", prefix = ".", data = other)))
        assertRefused(tar(Entry("virtola-machine.json/", '5')))
        assertRefused(tar(Entry("virtola-machine.json/x", data = other)))
    }

    @Test
    fun `the settings must come first and plainly`() {
        val rootfs = Entry("rootfs/", '5')
        val end = ByteArray(1024)
        assertRefused(raw(rootfs, config) + end)
        // No long name, pax name, prefix or link for them: a second reader
        // of the header (the preview) might not apply it.
        assertRefused(raw(longName("virtola-machine.json"), Entry("x", data = configData)) + end)
        assertRefused(raw(pax("path" to "virtola-machine.json"), Entry("x", data = configData)) + end)
        assertRefused(raw(Entry("virtola-machine.json", prefix = "rootfs", data = configData)) + end)
        assertRefused(raw(Entry("virtola-machine.json", link = "rootfs/x", data = configData)) + end)
        assertRefused(raw(Entry("virtola-machine.json", '2', "rootfs/x")) + end)
        // An empty block first: tar would skip it, the preview not.
        assertRefused(ByteArray(512) + raw(config) + end)
        for (bad in listOf(raw(rootfs, config), raw(longName("virtola-machine.json"), Entry("x", data = configData)))) {
            assertThrows(IOException::class.java) { configOf(bad) }
        }
    }

    @Test
    fun `settings that changed since the preview stop the import before anything is unpacked`() {
        val out = ByteArrayOutputStream()
        assertThrows(IOException::class.java) {
            MachineArchive.copyChecked(
                ByteArrayInputStream(tar(Entry("rootfs/", '5'))), out,
                acceptConfig = { throw IOException("The file changed since it was opened") },
            )
        }
        assertEquals(0, out.size())
    }

    // --- Names ----------------------------------------------------------------

    @Test
    fun `names outside the machine are refused`() {
        assertRefused(tar(Entry("/etc/passwd")))
        assertRefused(tar(Entry("rootfs/../../shared_prefs/x.xml")))
        assertRefused(tar(Entry("other/file")))
        assertRefused(tar(Entry("/rootfs/x")))
    }

    @Test
    fun `names are spelled plainly`() {
        // tar cannot make "rootfs/x/." and goes on reading its data as entries.
        assertRefused(tar(Entry("rootfs/x/.", data = raw(Entry("rootfs/hidden")))))
        assertRefused(tar(Entry("rootfs//x")))
        assertRefused(tar(Entry("rootfs/./x")))
        assertRefused(tar(Entry("././rootfs/x")))
        assertRefused(tar(longName("rootfs/" + "a".repeat(256)), Entry("rootfs/x")))
        assertAccepted(tar(Entry("./rootfs/", '5'), Entry("./rootfs/x"), Entry("rootfs/" + "a".repeat(93))))
    }

    @Test
    fun `the prefix is joined as tar joins it`() {
        val names = assertAccepted(tar(Entry("x", prefix = "rootfs"), Entry("y", prefix = "rootfs/")))
        assertEquals(listOf("rootfs/x", "rootfs/y"), names.drop(1))
        // Old GNU headers ("ustar  ") keep times there; tar takes them as a prefix all the same.
        assertRefused(tar(Entry("rootfs/x", prefix = "12345670123", magic = "ustar  \u0000")))
    }

    @Test
    fun `names are read up to a NUL, as tar does`() {
        assertRefused(tar(pax("path" to "rootfs/a\u0000/../../x"), Entry("rootfs/short")))
        // tar ends the name at the NUL: "other", outside the machine.
        assertRefused(tar(longName("other\u0000rootfs/x"), Entry("rootfs/short")))
    }

    // --- Links and folders ---------------------------------------------------

    @Test
    fun `writing through a symlink from the archive is refused`() {
        assertRefused(
            tar(
                Entry("rootfs/escape", '2', "/data/data/app.virtola/shared_prefs"),
                Entry("rootfs/escape/evil.xml", data = "x".toByteArray()),
            ),
        )
        // The symlink itself cannot be overwritten by a folder either.
        assertRefused(tar(Entry("rootfs/escape", '2', "/"), Entry("rootfs/escape", '5')))
    }

    @Test
    fun `hardlinks only to files of the archive unpacked before`() {
        assertRefused(tar(Entry("rootfs/x", '1', "/data/data/app.virtola/shared_prefs/a.xml")))
        assertRefused(tar(Entry("rootfs/x", '1', "rootfs/../../a")))
        assertRefused(tar(Entry("rootfs/x", '1', "rootfs/later"), Entry("rootfs/later")))
        assertRefused(tar(Entry("rootfs/d/", '5'), Entry("rootfs/x", '1', "rootfs/d")))
        assertRefused(tar(Entry("rootfs/s", '2', "/etc/passwd"), Entry("rootfs/x", '1', "rootfs/s")))
        assertRefused(tar(Entry("rootfs/x", '1', "virtola-machine.json")))
        assertRefused(tar(Entry("vault/key"), Entry("rootfs/x", '1', "vault/key")))
        assertRefused(
            tar(
                Entry("rootfs/escape", '2', "/data/data/app.virtola"),
                Entry("rootfs/x", '1', "rootfs/escape/shared_prefs/a.xml"),
            ),
        )
        assertAccepted(tar(Entry("rootfs/a"), Entry("rootfs/b", '1', "./rootfs/a")))
    }

    @Test
    fun `a link target on a plain file makes it a hardlink, and is refused`() {
        // tar links rootfs/h to the target and reads no data for it.
        assertRefused(tar(Entry("rootfs/t"), Entry("rootfs/h", link = "rootfs/t")))
        assertRefused(tar(Entry("rootfs/h", '\u0000', link = "/data/data/app.virtola/a")))
        assertRefused(tar(longName("rootfs/t", 'K'), Entry("rootfs/h", data = "x".toByteArray())))
        // Even an empty long link: tar tries to link to "" and reads no data.
        assertRefused(tar(longName("", 'K'), Entry("rootfs/h", data = raw(Entry("rootfs/hidden")))))
        assertRefused(tar(Entry("rootfs/d", '5', link = "rootfs/x")))
    }

    @Test
    fun `no name twice, and no file where a folder goes`() {
        assertRefused(tar(Entry("rootfs/a"), Entry("rootfs/a")))
        // tar cannot make a file inside a file, or replace a folder with
        // content, and then reads the file's data as entries.
        assertRefused(tar(Entry("rootfs/a"), Entry("rootfs/a/b", data = raw(Entry("rootfs/hidden")))))
        assertRefused(tar(Entry("rootfs/d/x"), Entry("rootfs/d", data = raw(Entry("rootfs/hidden")))))
        assertRefused(tar(Entry("rootfs/a"), Entry("rootfs/a", '5')))
        assertAccepted(tar(Entry("rootfs/d/", '5'), Entry("rootfs/d/x"), Entry("rootfs/d/", '5')))
    }

    @Test
    fun `nothing inside folders the owner cannot write to`() {
        assertRefused(tar(Entry("rootfs/d/", '5', mode = "0000555"), Entry("rootfs/d/x")))
        assertAccepted(tar(Entry("rootfs/proc/", '5', mode = "0000555"), Entry("rootfs/x")))
    }

    @Test
    fun `top-level entries only as what they are`() {
        // rootfs as a link would lend another machine's root filesystem.
        assertRefused(tar(Entry("rootfs", '2', "../other/rootfs")))
        assertRefused(tar(Entry("rootfs", '2', "/data/data/app.virtola/files/machines/other/rootfs")))
        assertRefused(tar(Entry("./rootfs/", '2', "../other/rootfs")))
        assertRefused(tar(Entry("vault", '2', "../other/vault")))
        assertRefused(tar(Entry("image.txt"), Entry("rootfs", '1', "image.txt")))
        assertRefused(tar(Entry("rootfs")))
        assertRefused(tar(Entry("image.txt", '5')))
        assertRefused(tar(pax("path" to "rootfs"), Entry("rootfs/harmless", '2', "../other/rootfs")))
        assertAccepted(tar(Entry("./rootfs/", '5'), Entry("vault/", '5'), Entry("image.txt", data = "x".toByteArray())))
    }

    @Test
    fun `the vault holds only files and folders`() {
        // The app writes the vault's files itself, following links.
        assertRefused(tar(Entry("vault/state.tmp", '2', "/data/data/app.virtola/shared_prefs/x.xml")))
        assertRefused(tar(Entry("vault/a"), Entry("vault/b", '1', "vault/a")))
        assertRefused(tar(Entry("vault/fifo", '6')))
        assertAccepted(tar(Entry("vault/blobs/", '5'), Entry("vault/blobs/1", data = ByteArray(10))))
    }

    // --- Where the data ends -------------------------------------------------

    @Test
    fun `sizes only on plain files`() {
        // tar reads no data for anything else, but entries in it.
        val hidden = raw(Entry("rootfs/hidden"))
        assertRefused(tar(Entry("rootfs/l", '2', "usr", data = hidden)))
        assertRefused(tar(Entry("rootfs/d", '5', data = hidden)))
        assertRefused(tar(Entry("rootfs/a"), Entry("rootfs/h", '1', "rootfs/a", data = hidden)))
        assertRefused(tar(Entry("rootfs/c", '3', data = hidden)))
        assertRefused(tar(Entry("rootfs/f", '6', data = hidden)))
        // A folder as a plain file with a "/" at the end (old tars).
        assertRefused(tar(Entry("rootfs/d/", '\u0000', data = hidden)))
        assertRefused(tar(Entry("rootfs/d/", '0')))
    }

    @Test
    fun `a header without a name is an empty block, as for tar`() {
        // tar skips it without reading its size, so its "data" are entries.
        val hidden = raw(Entry("rootfs/../../escape"))
        assertRefused(tar(Entry("", '5', prefix = "rootfs", data = hidden)))
        // Two in a row end the archive for tar: nothing after them is passed on.
        val bytes = tar(Entry("rootfs/a")) + raw(Entry("/etc/passwd"))
        assertEquals(bytes.size - 512, check(bytes).size)
        val names = mutableListOf<String>()
        check(raw(config) + ByteArray(512) + raw(Entry("rootfs/after")) + ByteArray(1024), names = names)
        assertEquals("rootfs/after", names.last())
    }

    @Test
    fun `size fields as tar reads them`() {
        val hidden = raw(Entry("rootfs/hidden"))
        // tar reads a size with a NUL in front as 0.
        assertRefused(tar(Entry("rootfs/f", data = hidden, sizeField = "\u000000000002000".toByteArray())))
        assertRefused(tar(Entry("rootfs/f", data = hidden, sizeField = "0000000 2000".toByteArray())))
        assertAccepted(tar(Entry("rootfs/f", data = hidden, sizeField = "  1000\u0000\u0000   ".toByteArray())))
        // Negative base-256, overflowing base-256, signed octal, junk.
        assertRefused(tar(Entry("rootfs/a", sizeField = ByteArray(12) { 0xff.toByte() })))
        assertRefused(tar(Entry("rootfs/a", sizeField = byteArrayOf(0x80.toByte()) + ByteArray(11) { 0x7f })))
        assertRefused(tar(Entry("rootfs/a", sizeField = "-0000000001\u0000".toByteArray())))
        assertRefused(tar(Entry("rootfs/a", sizeField = "0000000009x\u0000".toByteArray())))
        // Base-256 within range reads like octal.
        assertAccepted(tar(Entry("rootfs/a", sizeField = byteArrayOf(0x80.toByte()) + ByteArray(11))))
    }

    @Test
    fun `bad checksums, old headers and unknown entry types are refused`() {
        val bytes = tar(Entry("rootfs/a", data = "x".toByteArray()))
        assertRefused(bytes.copyOf().also { it[1024] = 'R'.code.toByte() })
        // Without "ustar" tar takes every entry for a plain file, pax and long names too.
        assertRefused(tar(Entry("rootfs/a", magic = "")))
        // GNU sparse files carry extra blocks the size does not count.
        assertRefused(tar(Entry("rootfs/sparse", 'S')))
        assertRefused(tar(Entry("rootfs/c", '7')))
        assertRefused(tar(Entry("rootfs/v", 'V')))
    }

    // --- pax --------------------------------------------------------------

    @Test
    fun `pax names and link targets are checked too`() {
        assertRefused(tar(pax("path" to "../outside"), Entry("rootfs/fine")))
        assertRefused(tar(Entry("rootfs/y"), pax("linkpath" to "/data/data/app.virtola/a"), Entry("rootfs/x", '1', "rootfs/y")))
        val names = assertAccepted(tar(pax("path" to "rootfs/long"), Entry("rootfs/PaxName")))
        assertEquals("rootfs/long", names.last())
    }

    @Test
    fun `pax keys tar reads differently are refused`() {
        // tar drops "RHT." and takes the rest: here a new name.
        assertRefused(tar(pax("RHT.path" to "rootfs/renamed"), Entry("rootfs/orig")))
        // tar skips blanks before the key.
        assertRefused(tar(Entry("PaxHeader", 'x', data = record("path=rootfs/renamed", sep = " \n").toByteArray()), Entry("rootfs/orig")))
        assertRefused(tar(Entry("PaxHeader", 'x', data = record("path=rootfs/renamed", sep = "  ").toByteArray()), Entry("rootfs/orig")))
        // Old GNU sparse files: another name, data spread out.
        assertRefused(tar(pax("GNU.sparse.name" to "rootfs/renamed"), Entry("rootfs/orig")))
        assertRefused(tar(pax("GNU.sparse.realsize" to "100000"), Entry("rootfs/orig", data = ByteArray(512))))
    }

    @Test
    fun `a newline in a pax value cannot fake a name`() {
        // A line-by-line reader would take "rootfs/fake"; tar takes the header name.
        assertRefused(tar(pax("comment" to "x\n99 path=rootfs/fake"), Entry("evil")))
        // Well-formed records with newlines in values are fine.
        assertAccepted(tar(pax("comment" to "two\nlines", "path" to "rootfs/long"), Entry("rootfs/PaxName")))
    }

    @Test
    fun `malformed pax records are refused`() {
        assertRefused(tar(Entry("PaxHeader", 'x', data = "99 path=rootfs/a\n".toByteArray()), Entry("rootfs/a")))
        assertRefused(tar(Entry("PaxHeader", 'x', data = "path=rootfs/a\n".toByteArray()), Entry("rootfs/a")))
        assertRefused(tar(Entry("PaxHeader", 'x', data = "8 novalue\n".toByteArray()), Entry("rootfs/a")))
        // tar gives up at a record this short, and ignores the path after it.
        val short = "5 a=\n" + record("path=rootfs/renamed")
        assertRefused(tar(Entry("PaxHeader", 'x', data = short.toByteArray()), Entry("rootfs/orig")))
    }

    @Test
    fun `pax sizes and global names are refused`() {
        assertRefused(tar(pax("size" to "1024"), Entry("rootfs/a")))
        assertRefused(tar(pax("path" to "elsewhere", type = 'g'), Entry("rootfs/a")))
        assertAccepted(tar(pax("comment" to "made elsewhere", type = 'g'), Entry("rootfs/a")))
    }

    @Test
    fun `a number field tar cannot read is refused in any entry`() {
        // tar stops unpacking there; found by the toybox comparison.
        assertRefused(tar(Entry("rootfs/", '5'), Entry("rootfs/f", mode = ".000755"), Entry("rootfs/g")))
        assertRefused(tar(Entry("rootfs/", '5'), Entry("rootfs/s", '2', "f", mode = "0000x55")))
        check(tar(Entry("rootfs/", '5'), Entry("rootfs/f", mode = " 000755")))
        // The settings too, which are read on their own before the rest.
        assertRefused(raw(Entry("virtola-machine.json", data = configData, mode = ".000755"), Entry("rootfs/", '5')) + ByteArray(1024))
    }

    @Test
    fun `content larger than the free space is refused`() {
        val bytes = tar(Entry("rootfs/big", data = ByteArray(4000)))
        assertRefused(bytes, limit = 3000)
        check(bytes, limit = 5000)
    }

    // --- Against toybox itself -------------------------------------------------

    private val toybox = System.getenv("VIRTOLA_TOYBOX_TAR")?.takeIf { File(it).canExecute() }

    /** Where toybox unpacks (VIRTOLA_TOYBOX_WORK, else the temp folder). */
    private val work = File(System.getenv("VIRTOLA_TOYBOX_WORK") ?: System.getProperty("java.io.tmpdir"))

    /**
     * [command] in a bubblewrap sandbox: the system read-only, /home, /tmp
     * and /run empty, no network, and only [writable] writable. Links
     * across mounts fail there (EXDEV), so toybox can't hard link files
     * from outside into [writable] either.
     */
    private fun sandboxed(writable: File, vararg command: String): ProcessBuilder {
        val tool = File(command[0])
        val readable = listOf(tool.absoluteFile.parentFile, tool.canonicalFile.parentFile).distinct()
        return ProcessBuilder(
            listOf(
                "bwrap", "--ro-bind", "/", "/",
                "--tmpfs", "/home", "--tmpfs", "/tmp", "--tmpfs", "/run",
                "--dev", "/dev", "--proc", "/proc",
            ) + readable.flatMap { listOf("--ro-bind", it.path, it.path) } + listOf(
                "--bind", writable.path, writable.path,
                "--chdir", writable.path,
                "--unshare-all", "--die-with-parent", "--new-session",
                "--",
            ) + command,
        )
    }

    /** Whether the sandbox works here (bwrap installed, user namespaces allowed). */
    private fun sandboxWorks(): Boolean = runCatching {
        val dir = Files.createTempDirectory(work.toPath(), "bwrap").toFile()
        try {
            val process = sandboxed(dir, "/bin/sh", "-c", "touch ok && ! touch /usr/.virtola-probe 2>/dev/null")
                .redirectErrorStream(true).start()
            process.inputStream.readBytes()
            process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0 && File(dir, "ok").exists()
        } finally {
            MachineInstaller.deleteTree(dir.toPath())
        }
    }.getOrDefault(false)

    /**
     * Unpacks [bytes] with toybox in a fresh folder, in the sandbox; if the
     * check accepted them, toybox must have read the same entries, and
     * nothing may have been made or linked outside that folder.
     */
    private fun differential(bytes: ByteArray) {
        val tar = toybox ?: return
        val names = mutableListOf<String>()
        val accepted = runCatching { check(bytes, names = names) }.isSuccess
        val dir = Files.createTempDirectory(work.toPath(), "tar").toFile()
        val errors = File.createTempFile("tar", ".err", work)
        try {
            val victim = File(dir, "victim").apply { writeText("outside") }
            val target = File(dir, "m").apply { mkdir() }
            val process = sandboxed(dir, tar, "-C", target.path, "-xvf", "-")
                .redirectError(errors).start()
            val writer = Thread { runCatching { process.outputStream.use { it.write(bytes) } } }.apply { start() }
            // Byte for byte, as the check reads names (Latin-1).
            val listed = process.inputStream.bufferedReader(Charsets.ISO_8859_1).readLines()
            assertTrue(process.waitFor(30, TimeUnit.SECONDS))
            writer.join()
            // A name with a newline would not list as one line.
            if (!accepted || names.any { '\n' in it }) return
            assertEquals("entries as toybox reads them (toybox: ${errors.readText().trim()})", names, listed)
            assertEquals(setOf("victim", "m"), dir.list()!!.toSet())
            assertEquals(1, Files.getAttribute(victim.toPath(), "unix:nlink"))
        } finally {
            // Removes links without following them, and makes folders
            // toybox left without permissions deletable.
            MachineInstaller.deleteTree(dir.toPath())
            errors.delete()
        }
    }

    @Test
    fun `mutated archives that pass the check read the same in toybox`() {
        assumeTrue("VIRTOLA_TOYBOX_TAR not set", toybox != null)
        assumeTrue("no bwrap sandbox here: toybox must not unpack hostile archives unconfined", sandboxWorks())
        val base = tar(
            Entry("rootfs/", '5'),
            longName("rootfs/" + "l".repeat(120)),
            Entry("short", data = "long name".toByteArray()),
            pax("path" to "rootfs/pax", "mtime" to "1"),
            Entry("rootfs/paxed", data = ByteArray(700) { 'p'.code.toByte() }),
            Entry("rootfs/s", '2', "/usr"),
            Entry("rootfs/f", data = raw(Entry("rootfs/../../hidden", '1', "../victim"))),
            Entry("rootfs/h", '1', "rootfs/f"),
        )
        val random = java.util.Random(1)
        var accepted = 0
        repeat(400) {
            val bytes = base.copyOf()
            // A few bytes of some block changed, its checksum made right
            // again, so that most mutants get past it.
            val block = random.nextInt(bytes.size / 512)
            repeat(1 + random.nextInt(3)) {
                val at = block * 512 + listOf(0, 100, 124, 135, 156, 157, 257, 345, random.nextInt(512))[random.nextInt(9)]
                bytes[at] = listOf(0, '/'.code, '.'.code, '0'.code, '1'.code, '5'.code, 'x'.code, 'L'.code, 'K'.code, ' '.code, 0x80, random.nextInt(256))[random.nextInt(12)].toByte()
            }
            val header = bytes.copyOfRange(block * 512, block * 512 + 512)
            if (random.nextBoolean()) {
                sign(header)
                header.copyInto(bytes, block * 512)
            }
            if (runCatching { check(bytes) }.isSuccess) accepted++
            differential(bytes)
        }
        assertTrue("some mutants pass: $accepted", accepted > 10)
    }
}
