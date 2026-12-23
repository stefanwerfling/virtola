package app.virtola

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException

/** The checks on imported machine files (MachineArchive.copyChecked). */
class MachineArchiveTest {

    private class Entry(val name: String, val type: Char = '0', val link: String = "", val data: ByteArray = ByteArray(0))

    private fun header(name: String, type: Char, link: String, size: Int): ByteArray {
        val h = ByteArray(512)
        fun put(text: String, at: Int, len: Int) {
            val bytes = text.toByteArray()
            require(bytes.size <= len) { "too long: $text" }
            bytes.copyInto(h, at)
        }
        put(name, 0, 100)
        put("0000644", 100, 8)
        put("%011o".format(size), 124, 12)
        h[156] = type.code.toByte()
        put(link, 157, 100)
        put("ustar", 257, 6)
        return h.also(::sign)
    }

    /** Writes the header checksum (bytes summed, the field counted as spaces). */
    private fun sign(h: ByteArray) {
        " ".repeat(8).toByteArray().copyInto(h, 148)
        val sum = h.sumOf { it.toInt() and 0xff }
        "%06o\u0000 ".format(sum).toByteArray().copyInto(h, 148)
    }

    private fun tar(vararg entries: Entry): ByteArray {
        val out = ByteArrayOutputStream()
        for (e in entries) {
            out.write(header(e.name, e.type, e.link, e.data.size))
            out.write(e.data)
            out.write(ByteArray((512 - e.data.size % 512) % 512))
        }
        out.write(ByteArray(1024))
        return out.toByteArray()
    }

    private fun pax(vararg pairs: Pair<String, String>, type: Char = 'x'): Entry {
        val text = pairs.joinToString("") { (k, v) ->
            val body = " $k=$v\n"
            // The length counts itself.
            var len = body.length + 1
            while ("$len$body".length != len) len++
            "$len$body"
        }
        return Entry("PaxHeader", type, data = text.toByteArray())
    }

    private fun check(bytes: ByteArray, limit: Long = Long.MAX_VALUE): ByteArray {
        val out = ByteArrayOutputStream()
        MachineArchive.copyChecked(ByteArrayInputStream(bytes), out, limit)
        return out.toByteArray()
    }

    private fun assertRefused(bytes: ByteArray, limit: Long = Long.MAX_VALUE) {
        assertThrows(IOException::class.java) { check(bytes, limit) }
    }

    @Test
    fun `a normal machine passes unchanged`() {
        val bytes = tar(
            Entry("virtola-machine.json", data = "{}".toByteArray()),
            Entry("rootfs/", '5'),
            Entry("rootfs/usr/bin/ls", data = ByteArray(1000)),
            // Debian is full of absolute symlinks; they stay inside the machine.
            Entry("rootfs/bin", '2', "usr/bin"),
            Entry("rootfs/etc/alternatives/vi", '2', "/usr/bin/vim.basic"),
            Entry("rootfs/usr/bin/perl", '1', "rootfs/usr/bin/perl5.40"),
        )
        assertEquals(bytes.size, check(bytes).size)
    }

    @Test
    fun `names outside the machine are refused`() {
        assertRefused(tar(Entry("/etc/passwd")))
        assertRefused(tar(Entry("rootfs/../../shared_prefs/x.xml")))
        assertRefused(tar(Entry("other/file")))
    }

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
    fun `hardlinks to files outside the machine are refused`() {
        assertRefused(tar(Entry("rootfs/x", '1', "/data/data/app.virtola/shared_prefs/a.xml")))
        assertRefused(tar(Entry("rootfs/x", '1', "rootfs/../../a")))
        assertRefused(
            tar(
                Entry("rootfs/escape", '2', "/data/data/app.virtola"),
                Entry("rootfs/x", '1', "rootfs/escape/shared_prefs/a.xml"),
            ),
        )
    }

    @Test
    fun `pax names and link targets are checked too`() {
        assertRefused(tar(pax("path" to "../outside"), Entry("rootfs/fine")))
        assertRefused(tar(pax("linkpath" to "/data/data/app.virtola/a"), Entry("rootfs/x", '1', "rootfs/y")))
    }

    @Test
    fun `top-level entries only as what they are`() {
        // rootfs as a link would lend another machine's root filesystem.
        assertRefused(tar(Entry("virtola-machine.json", data = "{}".toByteArray()), Entry("rootfs", '2', "../other/rootfs")))
        assertRefused(tar(Entry("rootfs", '2', "/data/data/app.virtola/files/machines/other/rootfs")))
        assertRefused(tar(Entry("./rootfs/", '2', "../other/rootfs")))
        assertRefused(tar(Entry("vault", '2', "../other/vault")))
        assertRefused(tar(Entry("rootfs", '1', "vault")))
        assertRefused(tar(Entry("rootfs")))
        assertRefused(tar(Entry("virtola-machine.json", '2', "../other/virtola-machine.json")))
        assertRefused(tar(Entry("image.txt", '5')))
        assertRefused(tar(pax("path" to "rootfs"), Entry("harmless", '2', "../other/rootfs")))
        check(tar(Entry("./rootfs/", '5'), Entry("vault/", '5'), Entry("image.txt", data = "x".toByteArray())))
    }

    @Test
    fun `a newline in a pax value cannot fake a name`() {
        // A line-by-line reader would take "rootfs/fake"; tar takes the header name.
        assertRefused(tar(pax("comment" to "x\n99 path=rootfs/fake"), Entry("evil")))
        // Well-formed records with newlines in values are fine.
        check(tar(pax("comment" to "two\nlines", "path" to "rootfs/long"), Entry("PaxName")))
    }

    @Test
    fun `malformed pax records are refused`() {
        assertRefused(tar(Entry("PaxHeader", 'x', data = "99 path=rootfs/a\n".toByteArray()), Entry("rootfs/a")))
        assertRefused(tar(Entry("PaxHeader", 'x', data = "path=rootfs/a\n".toByteArray()), Entry("rootfs/a")))
        assertRefused(tar(Entry("PaxHeader", 'x', data = "8 novalue\n".toByteArray()), Entry("rootfs/a")))
    }

    @Test
    fun `pax link targets are checked even though tar uses the header`() {
        // tar links to the header target; a harmless pax one must not hide it.
        assertRefused(tar(pax("linkpath" to "rootfs/ok"), Entry("rootfs/x", '1', "/data/data/app.virtola/a")))
        assertRefused(tar(pax("linkpath" to "/data/data/app.virtola/a"), Entry("rootfs/x", '1', "rootfs/ok")))
    }

    @Test
    fun `pax sizes and global names are refused`() {
        assertRefused(tar(pax("size" to "1024"), Entry("rootfs/a")))
        assertRefused(tar(pax("path" to "elsewhere", type = 'g'), Entry("rootfs/a")))
        check(tar(pax("comment" to "made elsewhere", type = 'g'), Entry("rootfs/a")))
    }

    @Test
    fun `names are read up to a NUL, as tar does`() {
        assertRefused(tar(pax("path" to "rootfs/a\u0000/../../x"), Entry("short")))
        // tar ends the name at the NUL: "other", outside the machine.
        assertRefused(tar(Entry("././@LongLink", 'L', data = "other\u0000rootfs/x".toByteArray()), Entry("short")))
    }

    private fun withSize(bytes: ByteArray, field: ByteArray) = bytes.copyOf().also {
        field.copyInto(it, 124)
        sign(it)
    }

    @Test
    fun `bad size fields are refused`() {
        val plain = tar(Entry("rootfs/a"))
        // Negative base-256, overflowing base-256, signed octal, junk.
        assertRefused(withSize(plain, ByteArray(12) { 0xff.toByte() }))
        assertRefused(withSize(plain, byteArrayOf(0x80.toByte()) + ByteArray(11) { 0x7f }))
        assertRefused(withSize(plain, "-0000000001\u0000".toByteArray()))
        assertRefused(withSize(plain, "0000000009x\u0000".toByteArray()))
        // Base-256 within range reads like octal.
        check(withSize(plain, byteArrayOf(0x80.toByte()) + ByteArray(11)))
    }

    @Test
    fun `bad checksums and unknown entry types are refused`() {
        val bytes = tar(Entry("rootfs/a", data = "x".toByteArray()))
        assertRefused(bytes.copyOf().also { it[0] = 'R'.code.toByte() })
        // GNU sparse files carry extra blocks the size does not count.
        assertRefused(tar(Entry("rootfs/sparse", 'S')))
    }

    @Test
    fun `content larger than the free space is refused`() {
        val bytes = tar(Entry("rootfs/big", data = ByteArray(4000)))
        assertRefused(bytes, limit = 3000)
        check(bytes, limit = 5000)
    }
}
