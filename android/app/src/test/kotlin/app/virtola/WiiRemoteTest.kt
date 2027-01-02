package app.virtola

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The Wii Remote protocol and its mapping to a pad (WiiRemote). */
class WiiRemoteTest {
    private val sent = mutableListOf<ByteArray>()
    private var state: Map<Pair<Int, Int>, Int> = emptyMap()
    private val remote = WiiRemote(1, { sent += it; true }) { events ->
        state = events.associate { (type, code, value) -> (type to code) to value }
    }

    private fun bytes(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }
    private fun key(code: Int) = state[GamepadBridge.EV_KEY to code]
    private fun abs(code: Int) = state[GamepadBridge.EV_ABS to code]
    private fun last() = sent.last().map { it.toInt() and 0xFF }

    /** A status report: buttons, flags (0x02: extension plugged in), battery. */
    private fun status(extension: Boolean) =
        remote.report(bytes(0x20, 0, 0, if (extension) 0x02 else 0, 0, 0, 0xC0))

    private fun ack(report: Int, error: Int = 0) = remote.report(bytes(0x22, 0, 0, report, error))

    @Test
    fun startLightsThePlayersLedAndAsksForStatus() {
        remote.start()
        assertEquals(listOf(0x11, 0x20), sent[0].map { it.toInt() and 0xFF }) // player 1 (from 0): LED 2
        assertEquals(listOf(0x15, 0x00), sent[1].map { it.toInt() and 0xFF })
        assertNull(remote.extension)
    }

    @Test
    fun aRemoteAloneReportsButtonsContinuously() {
        status(extension = false)
        assertEquals(WiiRemote.Extension.NONE, remote.extension)
        assertEquals(listOf(0x12, 0x04, 0x30), last())
    }

    @Test
    fun setsUpANunchuk() {
        status(extension = true)
        assertEquals(listOf(0x16, 0x04, 0xA4, 0x00, 0xF0, 1, 0x55), last().take(7))
        assertEquals(22, sent.last().size)
        ack(0x16)
        assertEquals(listOf(0x16, 0x04, 0xA4, 0x00, 0xFB, 1, 0x00), last().take(7))
        ack(0x16)
        assertEquals(listOf(0x17, 0x04, 0xA4, 0x00, 0xFA, 0x00, 6), last())
        // Read reply: buttons, size-1 << 4 | error, address low bytes, data.
        remote.report(bytes(0x21, 0, 0, 0x50, 0x00, 0xFA, 0x00, 0x00, 0xA4, 0x20, 0x00, 0x00, *IntArray(10)))
        assertEquals(WiiRemote.Extension.NUNCHUK, remote.extension)
        assertEquals(listOf(0x12, 0x04, 0x32), last())
    }

    @Test
    fun aStatusReportNeedsTheReportingModeAgain() {
        status(extension = false)
        sent.clear()
        status(extension = false)
        assertEquals(listOf(0x12, 0x04, 0x30), last())
    }

    @Test
    fun pullingTheExtensionOutFallsBackToTheRemote() {
        status(extension = true)
        ack(0x16)
        ack(0x16)
        remote.report(bytes(0x21, 0, 0, 0x50, 0x00, 0xFA, 0x00, 0x00, 0xA4, 0x20, 0x01, 0x01, *IntArray(10)))
        assertEquals(WiiRemote.Extension.CLASSIC, remote.extension)
        status(extension = false)
        assertEquals(WiiRemote.Extension.NONE, remote.extension)
        assertEquals(listOf(0x12, 0x04, 0x30), last())
    }

    @Test
    fun aFailedInitLeavesTheRemoteAlone() {
        status(extension = true)
        ack(0x16, error = 7)
        assertEquals(WiiRemote.Extension.UNSUPPORTED, remote.extension)
        assertEquals(listOf(0x12, 0x04, 0x30), last())
    }

    @Test
    fun identifiesExtensions() {
        assertEquals(WiiRemote.Extension.NUNCHUK, WiiRemote.identify(bytes(0, 0, 0xA4, 0x20, 0, 0)))
        assertEquals(WiiRemote.Extension.CLASSIC, WiiRemote.identify(bytes(0, 0, 0xA4, 0x20, 1, 1)))
        assertEquals(WiiRemote.Extension.CLASSIC, WiiRemote.identify(bytes(1, 0, 0xA4, 0x20, 1, 1))) // Pro
        assertEquals(WiiRemote.Extension.UNSUPPORTED, WiiRemote.identify(bytes(0, 0, 0xA4, 0x20, 4, 2))) // Balance Board
        assertEquals(WiiRemote.Extension.UNSUPPORTED, WiiRemote.identify(bytes(0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF)))
    }

    @Test
    fun aRemoteAloneIsHeldSideways() {
        status(extension = false)
        // Up (points left when sideways), 2 and Home.
        remote.report(bytes(0x30, 0x08, 0x81))
        assertEquals(1, key(GamepadBridge.BTN_SOUTH))
        assertEquals(1, key(GamepadBridge.BTN_MODE))
        assertEquals(0, key(GamepadBridge.BTN_EAST))
        assertEquals(-1, abs(GamepadBridge.ABS_HAT0X))
        assertEquals(0, abs(GamepadBridge.ABS_HAT0Y))
        // Right (points up), 1 and +.
        remote.report(bytes(0x30, 0x12, 0x02))
        assertEquals(0, key(GamepadBridge.BTN_SOUTH))
        assertEquals(1, key(GamepadBridge.BTN_EAST))
        assertEquals(1, key(GamepadBridge.BTN_START))
        assertEquals(0, abs(GamepadBridge.ABS_HAT0X))
        assertEquals(-1, abs(GamepadBridge.ABS_HAT0Y))
    }

    @Test
    fun aNunchukAddsItsStickAndButtons() {
        status(extension = true)
        ack(0x16)
        ack(0x16)
        remote.report(bytes(0x21, 0, 0, 0x50, 0x00, 0xFA, 0x00, 0x00, 0xA4, 0x20, 0x00, 0x00, *IntArray(10)))
        // A held; stick full right and up; Z pressed (bit 0 low), C not.
        remote.report(bytes(0x32, 0x00, 0x08, 228, 228, 0x80, 0x80, 0x80, 0x02, 0, 0))
        assertEquals(1, key(GamepadBridge.BTN_SOUTH))
        assertEquals(1, key(GamepadBridge.BTN_TL))
        assertEquals(0, key(GamepadBridge.BTN_EAST))
        assertEquals(32767, abs(GamepadBridge.ABS_X))
        assertEquals(-32767, abs(GamepadBridge.ABS_Y))
        // Centred, nothing pressed.
        remote.report(bytes(0x32, 0x00, 0x00, 128, 128, 0x80, 0x80, 0x80, 0x03, 0, 0))
        assertEquals(0, key(GamepadBridge.BTN_TL))
        assertEquals(0, abs(GamepadBridge.ABS_X))
        assertEquals(0, abs(GamepadBridge.ABS_Y))
    }

    @Test
    fun decodesAClassicController() {
        // Left stick centred (32, 32), right stick centred (16, 16): RX = 0b10000.
        // Left trigger 31 (LT bits 4:3 in byte 2, 2:0 in byte 3), right trigger 0.
        // Buttons (pressed is 0): b and + pressed, D-pad left.
        val e = bytes(
            0x80 or 32, // RX<4:3> = 10, LX = 32
            0x00 or 32, // RX<2:1> = 00, LY = 32
            0x00 or 0x60 or 16, // RX<0> = 0, LT<4:3> = 11, RY = 16
            0xE0 or 0, // LT<2:0> = 111, RT = 0
            0xFF and 0x04.inv(), // + pressed
            0xFF and 0x40.inv() and 0x02.inv(), // b and D-pad left
        )
        val s = WiiRemote.classic(e, remoteHome = false).associate { (t, c, v) -> (t to c) to v }
        assertEquals(1, s[GamepadBridge.EV_KEY to GamepadBridge.BTN_SOUTH])
        assertEquals(1, s[GamepadBridge.EV_KEY to GamepadBridge.BTN_START])
        assertEquals(0, s[GamepadBridge.EV_KEY to GamepadBridge.BTN_EAST])
        assertEquals(0, s[GamepadBridge.EV_KEY to GamepadBridge.BTN_MODE])
        assertEquals(0, s[GamepadBridge.EV_ABS to GamepadBridge.ABS_X])
        assertEquals(0, s[GamepadBridge.EV_ABS to GamepadBridge.ABS_Y])
        assertEquals(0, s[GamepadBridge.EV_ABS to GamepadBridge.ABS_RX])
        assertEquals(0, s[GamepadBridge.EV_ABS to GamepadBridge.ABS_RY])
        assertEquals(255, s[GamepadBridge.EV_ABS to GamepadBridge.ABS_Z])
        assertEquals(0, s[GamepadBridge.EV_ABS to GamepadBridge.ABS_RZ])
        assertEquals(-1, s[GamepadBridge.EV_ABS to GamepadBridge.ABS_HAT0X])
        assertEquals(0, s[GamepadBridge.EV_ABS to GamepadBridge.ABS_HAT0Y])
    }

    @Test
    fun theStateAlwaysHasEveryKeyAndAxis() {
        val s = WiiRemote.sideways(0, 0)
        assertEquals(GamepadBridge.PAD_KEYS.size + GamepadBridge.PAD_AXES.size, s.size)
    }

    @Test
    fun ledsPerPlayer() {
        assertEquals(0x10.toByte(), WiiRemote.leds(0))
        assertEquals(0x80.toByte(), WiiRemote.leds(3))
        assertEquals(0x30.toByte(), WiiRemote.leds(4))
        assertArrayEquals(
            (0 until 8).map { WiiRemote.leds(it) }.distinct().toByteArray(),
            (0 until 8).map { WiiRemote.leds(it) }.toByteArray(),
        )
    }
}
