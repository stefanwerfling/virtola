package app.virtola

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.Closeable
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Shares USB devices plugged into the phone with machines, for programs that
 * use libusb (see native/usb/virtola-usb.c).
 *
 * Android only lets an app use a USB device after the user allows it in a
 * system dialog. While a machine runs, Virtola asks for every plugged device
 * that Android does not use itself (keyboards, mice, hubs, storage, audio and
 * video stay with Android). An allowed device gets a sysfs-like entry in the
 * machine (/sys/bus/usb/devices) and a node in /dev/bus/usb; opening the node
 * hands the program Android's usbfs descriptor through a Unix socket.
 *
 * Programs see devices that are there when they start; there are no hotplug
 * events. Serial adapters are lent as serial ports instead (see SerialBridge).
 */
object UsbBridge : MachineServiceType {
    override val id = "usb"

    override fun open(machine: MachineServiceContext): MachineService = object : MachineService {
        private var server: Closeable? = null

        override fun started() {
            server = start(machine.context, machine.id, machine.rootfs)
        }

        override fun close() {
            server?.close()
        }
    }

    private const val TAG = "VirtolaUsb"
    private const val ACTION_PERMISSION = "app.virtola.USB_PERMISSION"

    /** Relative to the root filesystem (see virtola-usb.c). */
    private const val SOCKET = "tmp/virtola-usb.sock"
    const val GUEST_SYS = "/sys/bus/usb/devices"
    const val GUEST_DEV = "/dev/bus/usb"

    /** Interface classes Android itself uses; such devices are not offered. */
    private val ANDROID_CLASSES = setOf(
        UsbConstants.USB_CLASS_HID,
        UsbConstants.USB_CLASS_HUB,
        UsbConstants.USB_CLASS_MASS_STORAGE,
        UsbConstants.USB_CLASS_AUDIO,
        UsbConstants.USB_CLASS_VIDEO,
    )

    private class Machine(val sys: File, val dev: File)

    private val lock = Any()
    private val machines = mutableMapOf<String, Machine>()
    /** Open devices by name (/dev/bus/usb/BBB/DDD). */
    private val open = mutableMapOf<String, UsbDeviceConnection>()
    /** Devices asked for since they were plugged in, so the user is asked once. */
    private val asked = mutableSetOf<String>()
    private var receiver: BroadcastReceiver? = null

    /** Host directories bound to [GUEST_SYS] and [GUEST_DEV] in the machine. */
    fun sysDir(context: Context, id: String) = File(context.filesDir, "machines/$id/usb/sys")
    fun devDir(context: Context, id: String) = File(context.filesDir, "machines/$id/usb/dev")

    /** Shares USB devices with a machine until the result is closed. */
    fun start(context: Context, id: String, rootfs: File): Closeable {
        val app = context.applicationContext
        val machine = Machine(sysDir(app, id), devDir(app, id))
        // Empty what a previous run left; the directories themselves are bound.
        listOf(machine.sys, machine.dev).forEach { dir ->
            dir.mkdirs()
            dir.listFiles()?.forEach { MachineInstaller.deleteTree(it.toPath()) }
        }

        val server = serve(id, File(rootfs, SOCKET))
        synchronized(lock) {
            machines[id] = machine
            if (receiver == null) register(app)
            open.forEach { (name, connection) -> export(machine, name, connection) }
        }
        scan(app)
        return Closeable {
            server.close()
            synchronized(lock) {
                machines.remove(id)
                if (machines.isEmpty()) {
                    runCatching { app.unregisterReceiver(receiver) }
                    receiver = null
                    open.values.forEach { it.close() }
                    open.clear()
                    asked.clear()
                }
            }
        }
    }

    private fun register(context: Context) {
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                val device = intent.usbDevice() ?: return
                when (intent.action) {
                    UsbManager.ACTION_USB_DEVICE_ATTACHED -> offer(c, device)
                    UsbManager.ACTION_USB_DEVICE_DETACHED -> remove(device.deviceName)
                    ACTION_PERMISSION ->
                        if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) add(c, device)
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(ACTION_PERMISSION)
        }
        // Not exported: the permission result is sent by the system to our
        // explicit PendingIntent; attach/detach are protected broadcasts.
        context.registerReceiver(r, filter, Context.RECEIVER_NOT_EXPORTED)
        receiver = r
    }

    @Suppress("DEPRECATION")
    private fun Intent.usbDevice(): UsbDevice? =
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }

    private fun scan(context: Context) {
        val manager = context.getSystemService(UsbManager::class.java) ?: return
        manager.deviceList.values.forEach { offer(context, it) }
    }

    /** Whether Android uses the device itself (all its interfaces are of such classes). */
    private fun usedByAndroid(device: UsbDevice): Boolean {
        val classes = (0 until device.interfaceCount).map { device.getInterface(it).interfaceClass }
        return device.deviceClass in ANDROID_CLASSES ||
            (classes.isNotEmpty() && classes.all { it in ANDROID_CLASSES })
    }

    private fun offer(context: Context, device: UsbDevice) {
        if (usedByAndroid(device)) return
        val manager = context.getSystemService(UsbManager::class.java) ?: return
        if (manager.hasPermission(device)) {
            add(context, device)
            return
        }
        synchronized(lock) {
            if (machines.isEmpty() || !asked.add(device.deviceName)) return
        }
        val intent = Intent(ACTION_PERMISSION).setPackage(context.packageName)
        // Mutable: the system adds the device and the user's answer.
        val pending = PendingIntent.getBroadcast(
            context, device.deviceId, intent,
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        manager.requestPermission(device, pending)
    }

    private fun add(context: Context, device: UsbDevice) {
        val manager = context.getSystemService(UsbManager::class.java) ?: return
        // Serial adapters become /dev/ttyACM0 or /dev/ttyUSB0 instead, if a
        // machine has that port free.
        if (SerialBridge.handles(device) && SerialBridge.attach(context, device)) return
        synchronized(lock) {
            if (device.deviceName in open || machines.isEmpty()) return
            val connection = manager.openDevice(device) ?: run {
                Log.w(TAG, "Cannot open ${device.deviceName}")
                return
            }
            open[device.deviceName] = connection
            machines.values.forEach { export(it, device.deviceName, connection, device) }
            Log.i(TAG, "Shared ${device.deviceName} (${device.productName})")
        }
    }

    private fun remove(name: String) = synchronized(lock) {
        SerialBridge.detach(name)
        asked.remove(name)
        open.remove(name)?.close() ?: return@synchronized
        val (bus, dev) = busAndDevice(name) ?: return@synchronized
        machines.values.forEach { m ->
            MachineInstaller.deleteTree(File(m.sys, sysName(bus, dev)).toPath())
            File(m.dev, "%03d/%03d".format(bus, dev)).delete()
        }
    }

    private fun busAndDevice(name: String): Pair<Int, Int>? {
        val parts = name.removePrefix("$GUEST_DEV/").split('/')
        return if (parts.size == 2) {
            (parts[0].toIntOrNull() ?: return null) to (parts[1].toIntOrNull() ?: return null)
        } else {
            null
        }
    }

    /** The entry's name in sysfs; real ones name the port path, which Android hides. */
    private fun sysName(bus: Int, dev: Int) = "$bus-$dev"

    /** Writes the device's sysfs entry and /dev node into a machine. */
    private fun export(m: Machine, name: String, connection: UsbDeviceConnection, device: UsbDevice? = null) {
        val (bus, dev) = busAndDevice(name) ?: return
        val raw = connection.rawDescriptors ?: return
        if (raw.size < 18) return
        fun u16(i: Int) = (raw[i].toInt() and 0xff) or ((raw[i + 1].toInt() and 0xff) shl 8)
        val vendor = u16(8)
        val product = u16(10)
        val bcd = u16(12)
        // The first configuration descriptor follows the device descriptor.
        val config = if (raw.size > 23) raw[18 + 5].toInt() and 0xff else 1

        val dir = File(m.sys, sysName(bus, dev)).apply { mkdirs() }
        fun attr(file: String, value: String) = File(dir, file).writeText("$value\n")
        File(dir, "uevent").writeText(
            """
            |MAJOR=189
            |MINOR=${(bus - 1) * 128 + dev - 1}
            |DEVNAME=bus/usb/%03d/%03d
            |DEVTYPE=usb_device
            |DRIVER=usb
            |PRODUCT=%x/%x/%x
            |TYPE=%d/%d/%d
            |BUSNUM=%03d
            |DEVNUM=%03d
            |""".trimMargin().format(
                bus, dev, vendor, product, bcd,
                raw[4].toInt() and 0xff, raw[5].toInt() and 0xff, raw[6].toInt() and 0xff,
                bus, dev,
            ),
        )
        File(dir, "descriptors").writeBytes(raw)
        attr("busnum", bus.toString())
        attr("devnum", dev.toString())
        attr("idVendor", "%04x".format(vendor))
        attr("idProduct", "%04x".format(product))
        attr("bcdDevice", "%04x".format(bcd))
        attr("bConfigurationValue", config.toString())
        attr("bNumConfigurations", (raw[17].toInt() and 0xff).toString())
        // Android does not tell the speed; report high speed (USB 2.0).
        attr("speed", "480")
        device?.manufacturerName?.let { attr("manufacturer", it) }
        device?.productName?.let { attr("product", it) }
        runCatching { device?.serialNumber }.getOrNull()?.let { attr("serial", it) }
        val subsystem = File(dir, "subsystem")
        if (!subsystem.exists()) Os.symlink("../../../bus/usb", subsystem.path)

        File(m.dev, "%03d".format(bus)).mkdirs()
        File(m.dev, "%03d/%03d".format(bus, dev)).createNewFile()
    }

    /** Answers "OPEN BBB/DDD" with the device's descriptor (SCM_RIGHTS). */
    private fun serve(id: String, file: File): Closeable {
        file.delete()
        val listener = LocalSocket(LocalSocket.SOCKET_STREAM)
        listener.bind(LocalSocketAddress(file.path, LocalSocketAddress.Namespace.FILESYSTEM))
        val server = LocalServerSocket(listener.fileDescriptor)
        val running = AtomicBoolean(true)
        Thread {
            while (running.get()) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                // A program that hangs up before the answer must not end the app.
                runCatching { client.use { answer(it) } }.onFailure { Log.d(TAG, "USB client ended: ${it.message}") }
            }
        }.apply { name = "usb-$id"; isDaemon = true }.start()
        return Closeable {
            running.set(false)
            runCatching { Os.shutdown(listener.fileDescriptor, OsConstants.SHUT_RDWR) }
            runCatching { listener.close() }
            file.delete()
        }
    }

    private fun answer(client: LocalSocket) {
        val line = StringBuilder()
        val input = client.inputStream
        while (line.length < 32) {
            val c = input.read()
            if (c < 0 || c == '\n'.code) break
            line.append(c.toChar())
        }
        val node = line.removePrefix("OPEN ").toString()
        val connection = synchronized(lock) { open["$GUEST_DEV/$node"] }
        if (connection == null) {
            client.outputStream.write(OsConstants.ENODEV)
            return
        }
        ParcelFileDescriptor.fromFd(connection.fileDescriptor).use { fd ->
            client.setFileDescriptorsForSend(arrayOf(fd.fileDescriptor))
            client.outputStream.write(0)
            client.outputStream.flush()
        }
    }
}
