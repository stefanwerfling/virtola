package app.virtola

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The GPU as machines see it on the PCI bus (SystemInfo). */
class SystemInfoTest {
    @Test
    fun adrenoNameAndDevice() {
        assertEquals("Adreno 740v2" to 0x0740, SystemInfo.adreno("Adreno740v2"))
        assertEquals("Adreno 650" to 0x0650, SystemInfo.adreno("Adreno650"))
        assertEquals("Adreno 830" to 0x0830, SystemInfo.adreno("Adreno830"))
        assertNull(SystemInfo.adreno("Mali-G710"))
        assertNull(SystemInfo.adreno(""))
    }

    @Test
    fun configSpaceHeader() {
        val config = SystemInfo.configSpace(0x5143, 0x0740)
        assertEquals(256, config.size)
        fun bytes(from: Int, to: Int) = config.copyOfRange(from, to)
        // Vendor and device, little endian, as lspci reads them.
        assertArrayEquals(byteArrayOf(0x43, 0x51, 0x40, 0x07), bytes(0, 4))
        // Memory space and bus master on; no capability list.
        assertArrayEquals(byteArrayOf(0x06, 0x00, 0x00, 0x00), bytes(4, 8))
        // Class 03 (display), subclass 80 (other), header type 0.
        assertArrayEquals(byteArrayOf(0x80.toByte(), 0x03), bytes(0x0a, 0x0c))
        assertEquals(0, config[0x0e].toInt())
        // Subsystem: the same IDs.
        assertArrayEquals(byteArrayOf(0x43, 0x51, 0x40, 0x07), bytes(0x2c, 0x30))
    }

    @Test
    fun pciIdsNameTheGpu() {
        val ids = "# comment\n5143  Qualcomm Inc\n5145  Ensoniq (Old)\n\t3031  Concert AudioPCI\n"
        assertEquals(
            "# comment\n5143  Qualcomm Inc\n\t0740  Adreno 740v2\n5145  Ensoniq (Old)\n\t3031  Concert AudioPCI\n",
            SystemInfo.pciIds(ids, 0x5143, "\t0740  Adreno 740v2"),
        )
        // Without the vendor (an older list), both lines are added.
        assertEquals(
            "5145  Ensoniq (Old)\n5143  Qualcomm Inc\n\t0740  Adreno 740v2\n",
            SystemInfo.pciIds("5145  Ensoniq (Old)\n", 0x5143, "\t0740  Adreno 740v2"),
        )
    }
}
