package app.virtola

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The PIN and the recognition of Wii Remotes (WiiRemotePairing). */
class WiiRemotePairingTest {
    @Test
    fun pinIsTheAddressReversed() {
        val pin = WiiRemotePairing.pinFor("00:1F:32:AB:CD:EF")
        assertArrayEquals(
            byteArrayOf(0xEF.toByte(), 0xCD.toByte(), 0xAB.toByte(), 0x32, 0x1F, 0x00),
            pin,
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun pinNeedsAnAddress() {
        WiiRemotePairing.pinFor("00:1F:32")
    }

    @Test
    fun recognisesWiiRemotes() {
        assertTrue(WiiRemotePairing.isWiiRemote("Nintendo RVL-CNT-01", null))
        assertTrue(WiiRemotePairing.isWiiRemote("Nintendo RVL-CNT-01-TR", null))
        // Name not known yet: the class of device (peripheral, joystick) has to do.
        assertTrue(WiiRemotePairing.isWiiRemote(null, 0x0504))
        assertFalse(WiiRemotePairing.isWiiRemote("Nintendo RVL-WBC-01", 0x0504))
        assertFalse(WiiRemotePairing.isWiiRemote("Pro Controller", 0x0508))
        assertFalse(WiiRemotePairing.isWiiRemote(null, 0x0540))
    }
}
