package app.virtola

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbManager
import android.os.SystemClock
import android.util.Log

/**
 * Reads Wii Remotes through a Mayflash DolphinBar in mode 4 and lends them
 * to machines as game controllers ([GamepadBridge]).
 *
 * Android cannot use a Wii Remote paired with the phone itself on every
 * phone (on the Galaxy S23 the kernel never starts its driver), so the
 * remotes pair with the bar instead, with its sync button. In mode 4 the
 * bar is a USB device 057e:0306 with one HID interface per remote (four):
 * each has an input endpoint that carries the remote's input reports
 * (report ID first), and output reports go out as HID SET_REPORT requests
 * on the control endpoint. That is how Dolphin's Android port uses it
 * (WiimoteAdapter.kt, IOAndroid.cpp); [WiiRemote] speaks the rest.
 *
 * A slot with no remote refuses output reports, so each slot is probed with
 * a status request about once a second until one answers. Remotes report
 * continuously, so a remote that stays silent is probed again and dropped
 * when it no longer answers.
 *
 * Runs while a machine runs ([GamepadBridge]); asks for the bar's USB
 * permission when it is plugged in.
 */
object DolphinBar {
    private const val TAG = "VirtolaDolphinBar"
    private const val ACTION_PERMISSION = "app.virtola.DOLPHINBAR_PERMISSION"

    const val VENDOR = 0x057E
    const val PRODUCT = 0x0306
    private const val SLOTS = 4

    /** The longest input report (0x3d) is 22 bytes. */
    private const val PAYLOAD = 23
    private const val READ_MS = 200
    private const val WRITE_MS = 1000
    private const val PROBE_MS = 1000L
    private const val SILENT_MS = 1500L

    // HID SET_REPORT to an interface, as Dolphin sends it.
    private const val REQUEST_TYPE = UsbConstants.USB_TYPE_CLASS or 0x01 or UsbConstants.USB_DIR_OUT
    private const val SET_REPORT = 0x09
    private const val REPORT_VALUE = (2 shl 8) or 0x52

    private val lock = Any()
    private var receiver: BroadcastReceiver? = null
    private var bar: Bar? = null
    private val asked = mutableSetOf<String>()

    fun isBar(device: UsbDevice) = device.vendorId == VENDOR && device.productId == PRODUCT

    fun start(context: Context) {
        synchronized(lock) {
            if (receiver != null) return
            receiver = register(context)
        }
        val manager = context.getSystemService(UsbManager::class.java) ?: return
        manager.deviceList.values.forEach { offer(context, it) }
    }

    fun stop(context: Context) {
        val (r, b) = synchronized(lock) {
            val pair = receiver to bar
            receiver = null
            bar = null
            asked.clear()
            pair
        }
        r?.let { runCatching { context.unregisterReceiver(it) } }
        b?.close()
    }

    private fun register(context: Context): BroadcastReceiver {
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                val device = intent.usbDevice() ?: return
                if (!isBar(device)) return
                when (intent.action) {
                    UsbManager.ACTION_USB_DEVICE_ATTACHED -> offer(c, device)
                    UsbManager.ACTION_USB_DEVICE_DETACHED -> gone(device)
                    ACTION_PERMISSION ->
                        if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                            open(c, device)
                        } else {
                            Log.i(TAG, "USB permission refused for ${device.deviceName}")
                        }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(ACTION_PERMISSION)
        }
        // Not exported: the permission result comes to our explicit
        // PendingIntent; attach/detach are protected broadcasts.
        context.registerReceiver(r, filter, Context.RECEIVER_NOT_EXPORTED)
        return r
    }

    @Suppress("DEPRECATION")
    private fun Intent.usbDevice(): UsbDevice? =
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }

    private fun offer(context: Context, device: UsbDevice) {
        if (!isBar(device)) return
        val manager = context.getSystemService(UsbManager::class.java) ?: return
        if (manager.hasPermission(device)) return open(context, device)
        synchronized(lock) {
            if (receiver == null || !asked.add(device.deviceName)) return
        }
        Log.i(TAG, "Asking for USB permission for ${device.deviceName}")
        val intent = Intent(ACTION_PERMISSION).setPackage(context.packageName)
        // Mutable: the system adds the device and the user's answer.
        val pending = PendingIntent.getBroadcast(
            context, device.deviceId, intent,
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        manager.requestPermission(device, pending)
    }

    private fun open(context: Context, device: UsbDevice) {
        synchronized(lock) {
            if (receiver == null || bar != null) return
            val manager = context.getSystemService(UsbManager::class.java) ?: return
            // Dolphin: the bar sometimes shows no interfaces until it is plugged in again.
            if (device.interfaceCount == 0) {
                Log.w(TAG, "${device.deviceName} has no interfaces; plug it in again")
                return
            }
            val connection = manager.openDevice(device) ?: run {
                Log.w(TAG, "Cannot open ${device.deviceName}")
                return
            }
            bar = Bar(device, connection).also { it.start() }
            Log.i(TAG, "DolphinBar ${device.deviceName} opened, ${device.interfaceCount} interfaces")
        }
    }

    private fun gone(device: UsbDevice) {
        val b = synchronized(lock) {
            asked.remove(device.deviceName)
            bar?.takeIf { it.device.deviceName == device.deviceName }?.also { bar = null }
        }
        b?.close()
        if (b != null) Log.i(TAG, "DolphinBar ${device.deviceName} unplugged")
    }

    private class Bar(val device: UsbDevice, val connection: UsbDeviceConnection) {
        @Volatile private var open = true
        private val threads = mutableListOf<Thread>()

        fun start() {
            for (i in 0 until minOf(SLOTS, device.interfaceCount)) {
                val intf = device.getInterface(i)
                // Force: the kernel's HID driver lets go of it.
                if (!connection.claimInterface(intf, true)) {
                    Log.w(TAG, "Cannot claim interface $i")
                    continue
                }
                val input = (0 until intf.endpointCount).map { intf.getEndpoint(it) }
                    .firstOrNull { it.direction == UsbConstants.USB_DIR_IN } ?: continue
                threads += Thread { run(i, input) }.apply {
                    name = "dolphinbar-$i"
                    isDaemon = true
                    start()
                }
            }
        }

        fun close() {
            open = false
            threads.forEach { it.join(2000) }
            for (i in 0 until minOf(SLOTS, device.interfaceCount)) {
                runCatching { connection.releaseInterface(device.getInterface(i)) }
            }
            connection.close()
        }

        private fun write(slot: Int, report: ByteArray): Boolean =
            connection.controlTransfer(REQUEST_TYPE, SET_REPORT, REPORT_VALUE, slot, report, report.size, WRITE_MS) >= 0

        /** One slot of the bar: probes it until a remote answers, then feeds that remote's reports. */
        private fun run(slot: Int, input: UsbEndpoint) {
            val buffer = ByteArray(PAYLOAD)
            var remote: WiiRemote? = null
            var controller: GamepadBridge.External? = null
            var heard = 0L
            var probed = 0L
            fun drop() {
                controller?.let { GamepadBridge.detach(it) }
                if (remote != null) Log.i(TAG, "Wii Remote on slot ${slot + 1} gone")
                controller = null
                remote = null
            }
            try {
                while (open) {
                    val now = SystemClock.elapsedRealtime()
                    if (remote == null && now - probed >= PROBE_MS) {
                        probed = now
                        if (write(slot, byteArrayOf(0x15, 0))) {
                            val c = GamepadBridge.attach("Wii Remote (DolphinBar slot ${slot + 1})")
                            if (c != null) {
                                controller = c
                                remote = WiiRemote(c.index, { write(slot, it) }) { GamepadBridge.update(c, it) }
                                    .also { it.start() }
                                heard = now
                                Log.i(TAG, "Wii Remote on slot ${slot + 1} is player ${c.index + 1}")
                            }
                        }
                    }
                    val n = connection.bulkTransfer(input, buffer, buffer.size, READ_MS)
                    val r = remote ?: continue
                    if (n > 0) {
                        heard = SystemClock.elapsedRealtime()
                        r.report(buffer.copyOf(n))
                    } else if (SystemClock.elapsedRealtime() - heard > SILENT_MS) {
                        // A status request also makes it report again.
                        if (r.requestStatus()) heard = SystemClock.elapsedRealtime() else drop()
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Slot ${slot + 1} stopped", e)
            } finally {
                drop()
            }
        }
    }
}
