package app.virtola

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.util.Log
import java.io.Closeable
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet

/**
 * A machine's Bluetooth serial ports, /dev/rfcomm0 and /dev/rfcomm1, as
 * Linux's rfcomm(1) makes them (Linux makes them in the kernel, which
 * Android gives no app; these are [PtyPort]s). "rfcomm bind 0 <address>"
 * in the machine (bluetooth-bridge.py) ties a port to a device; as with
 * Linux, the connection (RFCOMM, the Serial Port Profile) is made when a
 * program opens the port, and ends when the last program closes it or the
 * device hangs up.
 *
 * Without a channel, the device's Serial Port service is looked up (SDP),
 * which is what Android offers apps; a channel given is used through
 * BluetoothDevice's hidden createRfcommSocket, where Android allows it.
 */
internal class BluetoothSerial(
    private val context: Context,
    machineId: String,
    private val part: HardwareReport.Part,
) : Closeable {
    class Binding(val address: String, val channel: Int)

    /** Told of a port's [Port.state] when it changes: (port, state). */
    val listeners = CopyOnWriteArraySet<(Int, String) -> Unit>()

    val ports: List<Port> = (0 until PORTS).mapNotNull { number ->
        runCatching { Port(number, machineId) }
            .onFailure { Log.w(TAG, "No rfcomm$number for $machineId", it) }
            .getOrNull()
    }

    val binds get() = ports.map { ContainerRuntime.Bind(it.pty.path, "/dev/rfcomm${it.number}") }

    init {
        ports.forEach { it.pty.start() }
    }

    fun port(number: Int) = ports.firstOrNull { it.number == number }

    override fun close() {
        ports.forEach { it.close() }
    }

    inner class Port(val number: Int, machineId: String) : Closeable {
        val pty = PtyPort(context, "rfcomm$number-$machineId", ::onEvent, ::fromMachine)
        @Volatile var binding: Binding? = null
            private set
        /** "idle", "connecting", "connected" or "failed" (connecting failed, or the device hung up). */
        @Volatile var state = "idle"
            private set
        @Volatile private var socket: BluetoothSocket? = null
        @Volatile private var open = false
        private val lock = Object()

        fun bind(binding: Binding?) {
            hangUp()
            this.binding = binding
            set("idle")
            // Bound while a program has it open (as "rfcomm connect" does): connected now.
            if (open) connect()
        }

        override fun close() {
            hangUp()
            pty.close()
        }

        private fun onEvent(event: String) {
            when (event.substringBefore(' ')) {
                "OPEN" -> {
                    open = true
                    connect()
                }
                "CLOSE" -> {
                    open = false
                    hangUp()
                    set("idle")
                }
            }
        }

        /** What a program writes waits while connecting; without a connection it is dropped. */
        private fun fromMachine(buf: ByteArray, n: Int) {
            synchronized(lock) {
                val end = System.currentTimeMillis() + CONNECT_MS
                while (state == "connecting" && System.currentTimeMillis() < end) lock.wait(250)
            }
            val s = socket ?: return
            runCatching { s.outputStream.write(buf, 0, n) }.onFailure { Log.d(TAG, "rfcomm$number: ${it.message}") }
        }

        @SuppressLint("MissingPermission")
        private fun connect() {
            val b = binding ?: return
            synchronized(lock) {
                if (socket != null || state == "connecting") return
                set("connecting")
            }
            Thread {
                val s = runCatching { open(b) }.onFailure {
                    Log.d(TAG, "rfcomm$number to ${b.address}: ${it.message}")
                }.getOrNull()
                synchronized(lock) {
                    if (s == null || !open || binding !== b) {
                        runCatching { s?.close() }
                        if (s == null) part.change { count(this, "rfcomm_failed") }
                        set(if (s == null) "failed" else "idle")
                        return@Thread
                    }
                    socket = s
                    set("connected")
                }
                val connected = s ?: return@Thread
                part.change { count(this, "rfcomm") }
                val buf = ByteArray(4096)
                while (true) {
                    val n = runCatching { connected.inputStream.read(buf) }.getOrDefault(-1)
                    if (n < 0) break
                    if (n > 0) pty.write(buf, n)
                }
                synchronized(lock) {
                    if (socket === connected) {
                        socket = null
                        set("failed")
                    }
                }
                runCatching { connected.close() }
            }.apply { name = "rfcomm$number"; isDaemon = true }.start()
        }

        @SuppressLint("MissingPermission")
        private fun open(b: Binding): BluetoothSocket {
            val adapter: BluetoothAdapter = context.getSystemService(BluetoothManager::class.java)?.adapter
                ?: error("no Bluetooth")
            val device = adapter.getRemoteDevice(b.address)
            // A search beside it slows connecting down a lot.
            runCatching { adapter.cancelDiscovery() }
            val s = (if (b.channel > 0) onChannel(device, b.channel) else null)
                ?: device.createRfcommSocketToServiceRecord(SPP)
            try {
                s.connect()
            } catch (e: Exception) {
                runCatching { s.close() }
                throw e
            }
            return s
        }

        private fun hangUp() {
            synchronized(lock) {
                val s = socket
                socket = null
                runCatching { s?.close() }
            }
        }

        private fun set(state: String) {
            synchronized(lock) {
                if (this.state == state) return
                this.state = state
                lock.notifyAll()
            }
            listeners.forEach { it(number, state) }
        }
    }

    private fun onChannel(device: BluetoothDevice, channel: Int): BluetoothSocket? = runCatching {
        BluetoothDevice::class.java.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
            .invoke(device, channel) as BluetoothSocket
    }.onFailure { Log.d(TAG, "createRfcommSocket: ${it.message}") }.getOrNull()

    private fun count(part: HardwareReport.Part, key: String) {
        part.runtime.put(key, part.runtime.optInt(key) + 1)
    }

    companion object {
        private const val TAG = "VirtolaBluetooth"
        const val PORTS = 2
        private const val CONNECT_MS = 20_000L
        /** The Serial Port Profile's service. */
        val SPP: UUID = UUID.fromString("00001101-0000-1000-8000-00805f9b34fb")
    }
}
