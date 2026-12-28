package app.virtola

import org.junit.Assert.assertEquals
import org.junit.Test

class MonitorsTest {
    @Test
    fun outputLineAsTheXServerReadsIt() {
        val out = Monitors.Output(1, 1920, 1080, 527, 296, 0xbeef, "Samsung TV")
        assertEquals("1 1920 1080 527 296 beef Samsung TV", out.line())
    }

    @Test
    fun negativeSerialIsWrittenAsUnsignedHex() {
        assertEquals("ffffffff", Monitors.Output(2, 1, 1, 1, 1, -1, "x").line().split(' ')[5])
    }

    @Test
    fun layoutGivesEdgesPerOutput() {
        val layout = Monitors.parseLayout("0 0 0 1548 720\n1 1548 0 1920 1080\n")
        assertEquals(mapOf(0 to listOf(0, 0, 1548, 720), 1 to listOf(1548, 0, 3468, 1080)), layout)
    }

    @Test
    fun layoutSkipsBrokenLines() {
        val layout = Monitors.parseLayout("\n7 0 0 10 10\n1 0 0 0 10\n2 a 0 10 10\n3 0 0 10 10 9\n2 5 6 10 20")
        assertEquals(mapOf(2 to listOf(5, 6, 15, 26)), layout)
    }
}
