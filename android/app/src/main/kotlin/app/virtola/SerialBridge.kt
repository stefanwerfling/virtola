package app.virtola

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.util.Log
import com.hoho.android.usbserial.driver.CdcAcmSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.TimeUnit

/**
 * Lends USB serial adapters plugged into the phone to machines, as
 * /dev/ttyACM0 (CDC-ACM devices such as Arduino boards) and /dev/ttyUSB0
 * (CH34x, CP210x, FTDI, PL2303 adapters).
 *
 * Android has no drivers for these that apps can use, so usb-serial-for-android
 * drives the adapter here. Each port of a machine is a pseudo-terminal made
 * by libvirtola-serial.so (native/serial) before the machine starts and bound
 * to the port's name; it passes data both ways and tells when a program
 * opens the port or changes the baud rate. While a program has the port
 * open, DTR and RTS are raised, as Linux does (this resets Arduino boards).
 *
 * Known limits: 8 data bits without parity only (Linux pseudo-terminals
 * offer nothing else); programs cannot set DTR and RTS themselves; one port
 * per adapter; the ports are always there, with or without an adapter.
 */
object SerialBridge : MachineServiceType {
    override val id = "serial"

    override fun open(machine: MachineServiceContext): MachineService = start(machine.context, machine.id)

    private const val TAG = "VirtolaSerial"
    private const val HELPER = "libvirtola-serial.so"
    private const val READ_TIMEOUT_MS = 200
    private const val WRITE_TIMEOUT_MS = 2000

    private enum class Kind(val prefix: String) { ACM("ttyACM"), USB("ttyUSB") }

    private class Line(val baud: Int, val stopBits: Int)

    /** One port of a machine and, while one is attached, its adapter. */
    private class Slot(val machineId: String, val kind: Kind, val name: String, val helper: Process) {
        val toMachine: OutputStream = helper.outputStream
        @Volatile var isOpen = false
        @Volatile var line = Line(9600, 1)
        @Volatile var port: UsbSerialPort? = null
        @Volatile var deviceName: String? = null
    }

    /** A running machine's ports: the binds for its start, and how to end them. */
    class Ports(override val binds: List<ContainerRuntime.Bind>, private val onClose: () -> Unit) : MachineService {
        override fun close() = onClose()
    }

    private val lock = Any()
    private val slots = mutableListOf<Slot>()

    /** Whether a driver here handles the device. */
    fun handles(device: UsbDevice) = UsbSerialProber.getDefaultProber().probeDevice(device) != null

    /** Makes the ports of a machine, to bind before it starts. */
    fun start(context: Context, machineId: String): Ports {
        val helper = File(context.applicationInfo.nativeLibraryDir, HELPER)
        val made = Kind.entries.mapNotNull { kind ->
            val name = "${kind.prefix}0"
            runCatching { startSlot(helper, machineId, kind, name) }
                .onFailure { Log.w(TAG, "No $name for $machineId", it) }
                .getOrNull()
        }
        synchronized(lock) { slots += made.map { it.second } }
        val binds = made.map { (pty, slot) -> ContainerRuntime.Bind(pty, "/dev/${slot.name}") }
        return Ports(binds) { made.forEach { stopSlot(it.second) } }
    }

    private fun startSlot(helper: File, machineId: String, kind: Kind, name: String): Pair<String, Slot> {
        val process = ProcessBuilder(helper.path).start()
        val events = process.errorStream.bufferedReader()
        // The first line names the pseudo-terminal.
        val first = runCatching { events.readLine() }.getOrNull().orEmpty()
        if (!first.startsWith("PTY /dev/pts/")) {
            process.destroy()
            throw IOException("helper said: $first")
        }
        val slot = Slot(machineId, kind, name, process)
        Thread {
            runCatching { events.forEachLine { onEvent(slot, it) } }
        }.apply { this.name = "serial-$name-$machineId"; isDaemon = true }.start()
        Thread {
            val buf = ByteArray(16384)
            val input = process.inputStream
            while (true) {
                val n = runCatching { input.read(buf) }.getOrDefault(-1)
                if (n < 0) break
                val port = slot.port ?: continue
                runCatching { port.write(buf.copyOf(n), WRITE_TIMEOUT_MS) }
                    .onFailure { Log.w(TAG, "Write to $name failed", it) }
            }
        }.apply { this.name = "serial-$name-out"; isDaemon = true }.start()
        return first.removePrefix("PTY ") to slot
    }

    private fun stopSlot(slot: Slot) {
        synchronized(lock) { slots.remove(slot) }
        release(slot)
        runCatching { slot.toMachine.close() }
        slot.helper.destroy()
        if (!slot.helper.waitFor(1, TimeUnit.SECONDS)) slot.helper.destroyForcibly()
    }

    private fun onEvent(slot: Slot, event: String) {
        val parts = event.split(' ')
        when (parts[0]) {
            "OPEN" -> {
                slot.isOpen = true
                applyLines(slot)
            }
            "CLOSE" -> {
                slot.isOpen = false
                applyLines(slot)
            }
            "LINE" -> if (parts.size == 5) {
                slot.line = Line(parts[1].toIntOrNull() ?: 9600, parts[4].toIntOrNull() ?: 1)
                applyLine(slot)
            }
        }
    }

    /** Passes the program's baud rate and stop bits to the adapter. */
    private fun applyLine(slot: Slot) {
        val port = slot.port ?: return
        val stop = if (slot.line.stopBits == 2) UsbSerialPort.STOPBITS_2 else UsbSerialPort.STOPBITS_1
        runCatching { port.setParameters(slot.line.baud, 8, stop, UsbSerialPort.PARITY_NONE) }
            .onFailure { Log.w(TAG, "${slot.name}: cannot set ${slot.line.baud} baud", it) }
    }

    /** DTR and RTS follow whether a program has the port open. */
    private fun applyLines(slot: Slot) {
        val port = slot.port ?: return
        runCatching {
            port.dtr = slot.isOpen
            port.rts = slot.isOpen
        }
    }

    /**
     * Gives an allowed adapter to the first running machine with a free port
     * of its kind; false if none is free or it cannot be opened.
     */
    fun attach(context: Context, device: UsbDevice): Boolean {
        val driver: UsbSerialDriver = UsbSerialProber.getDefaultProber().probeDevice(device) ?: return false
        val kind = if (driver is CdcAcmSerialDriver) Kind.ACM else Kind.USB
        val slot = synchronized(lock) {
            if (slots.any { it.deviceName == device.deviceName }) return true
            slots.firstOrNull { it.kind == kind && it.port == null } ?: return false
        }
        val manager = context.getSystemService(UsbManager::class.java) ?: return false
        val connection = manager.openDevice(device) ?: return false
        val port = driver.ports.first()
        try {
            port.open(connection)
        } catch (e: IOException) {
            Log.w(TAG, "Cannot open ${device.deviceName}", e)
            connection.close()
            return false
        }
        synchronized(lock) {
            slot.port = port
            slot.deviceName = device.deviceName
        }
        applyLine(slot)
        applyLines(slot)
        Thread {
            val buf = ByteArray(16384)
            while (slot.port === port) {
                val n = try {
                    port.read(buf, READ_TIMEOUT_MS)
                } catch (e: IOException) {
                    break
                }
                if (n > 0) runCatching { slot.toMachine.write(buf, 0, n); slot.toMachine.flush() }
            }
        }.apply { name = "serial-${slot.name}-in"; isDaemon = true }.start()
        Log.i(TAG, "${device.deviceName} (${device.productName}) is /dev/${slot.name} of ${slot.machineId}")
        return true
    }

    /** Ends the use of an adapter that was unplugged. */
    fun detach(deviceName: String) {
        val slot = synchronized(lock) { slots.firstOrNull { it.deviceName == deviceName } } ?: return
        release(slot)
    }

    private fun release(slot: Slot) {
        val port = synchronized(lock) {
            val p = slot.port
            slot.port = null
            slot.deviceName = null
            p
        } ?: return
        runCatching { port.close() }
    }
}
