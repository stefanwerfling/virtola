package app.virtola

import android.bluetooth.BluetoothGatt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class BluetoothBridgeTest {
    @Test
    fun valuesTravelAsHex() {
        val bytes = byteArrayOf(0, 1, 0x7f, -128, -1)
        assertEquals("00017f80ff", BluetoothBridge.hex(bytes))
        assertArrayEquals(bytes, BluetoothBridge.unhex("00017F80ff"))
        assertArrayEquals(ByteArray(0), BluetoothBridge.unhex(""))
        // What is not hex is left out, an odd digit too.
        assertArrayEquals(byteArrayOf(0x12, 0x34), BluetoothBridge.unhex("12 34 5"))
    }

    @Test
    fun gattErrorsAreBlueZs() {
        assertEquals("NotPermitted", BluetoothBridge.gattError(BluetoothGatt.GATT_READ_NOT_PERMITTED).first)
        assertEquals("NotAuthorized", BluetoothBridge.gattError(BluetoothGatt.GATT_INSUFFICIENT_ENCRYPTION).first)
        assertEquals("InvalidValueLength", BluetoothBridge.gattError(BluetoothGatt.GATT_INVALID_ATTRIBUTE_LENGTH).first)
        assertEquals("Failed" to "GATT error 133", BluetoothBridge.gattError(133))
    }
}
