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
        return h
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

    private fun pax(vararg pairs: Pair<String, String>): Entry {
        val text = pairs.joinToString("") { (k, v) ->
            val body = " $k=$v\n"
            // The length counts itself.
            var len = body.length + 1
            while ("$len$body".length != len) len++
            "$len$body"
        }
        return Entry("PaxHeader", 'x', data = text.toByteArray())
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
    fun `content larger than the free space is refused`() {
        val bytes = tar(Entry("rootfs/big", data = ByteArray(4000)))
        assertRefused(bytes, limit = 3000)
        check(bytes, limit = 5000)
    }
}
