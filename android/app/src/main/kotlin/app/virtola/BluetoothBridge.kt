package app.virtola

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Build
import android.provider.Settings
import android.system.Os
import android.system.OsConstants
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.util.IdentityHashMap
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The phone's Bluetooth for a machine. bluetooth-bridge.py in the machine
 * stands in for BlueZ (what Blueman and bluetoothctl talk to); it connects
 * to a Unix socket in the machine's /tmp, and this does what it asks with
 * Android's Bluetooth and tells it what the phone sees (protocol in
 * bluetooth-bridge.py).
 *
 * Android decides some things itself: pairing is confirmed in its own
 * dialog, and turning Bluetooth on or making the phone visible is asked of
 * the user. Apps cannot connect classic devices (headsets, keyboards) or
 * turn Bluetooth off, so those are left to Android's settings, opened for
 * the user. Bluetooth LE devices are connected here, over GATT, one
 * connection per machine and device ([Gatt]); searching also scans for LE
 * advertising, for what devices send there. Sound and input from Bluetooth devices reach the machine
 * already as the phone's (AudioBridge, the desktop's input).
 *
 * "Nearby devices" (Android 12 and later) is asked for only when a program
 * in the machine searches, pairs or switches something, not when Blueman
 * merely starts with the desktop.
 */
object BluetoothBridge : MachineServiceType {
    private const val TAG = "VirtolaBluetooth"

    /** Relative to the root filesystem (SOCKET in bluetooth-bridge.py). */
    private const val SOCKET = "tmp/virtola-bluetooth.sock"
    private const val PERMISSION_WAIT_MS = 25_000L
    private const val MAX_LINE = 16_384
    private const val ERROR = "org.bluez.Error."
    /** Android hides the phone's own address from apps and gives this. */
    private const val HIDDEN_ADDRESS = "02:00:00:00:00:00"
    /** BluetoothGatt.GATT_INSUFFICIENT_AUTHORIZATION, from Android 13 on. */
    private const val GATT_INSUFFICIENT_AUTHORIZATION = 8
    private const val CONNECT_MS = 35_000L
    private const val GATT_MS = 30_000L
    private const val MTU_MS = 5_000L
    /** The largest ATT MTU (Bluetooth Core 5.x); the device may take less. */
    private const val MTU = 517
    /** LE advertising of a device is passed on at most this often, unless it changes. */
    private const val ADVERTISING_MS = 1_000L
    /** Client Characteristic Configuration: turns notifications on and off. */
    private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    override val id = "bluetooth"
    override val permission: String? =
        if (Build.VERSION.SDK_INT >= 31) Manifest.permission.BLUETOOTH_CONNECT else null

    /** What to ask the user for: "Nearby devices" (connect and scan) on Android 12+, location before. */
    val permissions: Array<String> =
        if (Build.VERSION.SDK_INT >= 31) {
            arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    /** Whether DesktopActivity should ask for [permissions] when asked for [permission]. */
    fun asks(permission: String) = Build.VERSION.SDK_INT >= 31 &&
        (permission == Manifest.permission.BLUETOOTH_CONNECT || permission == Manifest.permission.BLUETOOTH_SCAN)

    override fun open(machine: MachineServiceContext): MachineService = object : MachineService {
        private val part = machine.report.part(id)
        private var server: Closeable? = null
        private val serial = BluetoothSerial(machine.context, machine.id, part)

        override val binds get() = serial.binds

        override fun started() {
            val adapter = adapter(machine.context)
            part.change {
                backend = if (adapter != null) "android" else "none"
                fallback = if (adapter == null) "the phone has no Bluetooth" else null
                measured.put("adapter", adapter != null)
                measured.put("enabled", adapter?.isEnabled ?: false)
                measured.put("permission", allowed(machine.context))
                listOf("connections", "discoveries", "found", "pairs", "pairs_failed", "refused", "gatt",
                    "gatt_failed", "rfcomm", "rfcomm_failed", "streams", "streams_failed").forEach {
                    runtime.put(it, 0)
                }
            }
            server = runCatching { serve(machine.context, machine.id, File(machine.rootfs, SOCKET), part, serial) }
                .onFailure { Log.w(TAG, "No Bluetooth for ${machine.id}", it) }.getOrNull()
        }

        override fun close() {
            server?.close()
            serial.close()
        }
    }

    private fun adapter(context: Context): BluetoothAdapter? =
        context.getSystemService(BluetoothManager::class.java)?.adapter

    /** Whether names, paired devices and pairing are allowed. */
    private fun allowed(context: Context) =
        permission == null || MachineServices.hasPermission(context, permission)

    /** Whether searching is allowed. */
    private fun mayScan(context: Context) = if (Build.VERSION.SDK_INT >= 31) {
        MachineServices.hasPermission(context, Manifest.permission.BLUETOOTH_SCAN)
    } else {
        MachineServices.hasPermission(context, Manifest.permission.ACCESS_FINE_LOCATION)
    }

    private fun serve(
        context: Context,
        machineId: String,
        file: File,
        part: HardwareReport.Part,
        serial: BluetoothSerial,
    ): Closeable {
        file.delete()
        val listener = LocalSocket(LocalSocket.SOCKET_STREAM)
        listener.bind(LocalSocketAddress(file.path, LocalSocketAddress.Namespace.FILESYSTEM))
        val server = LocalServerSocket(listener.fileDescriptor)
        val open = AtomicBoolean(true)
        val sessions = CopyOnWriteArraySet<Session>()
        Thread {
            while (open.get()) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                val session = Session(context.applicationContext, client, part, serial)
                sessions += session
                Thread {
                    runCatching { session.run() }.onFailure { Log.d(TAG, "Bluetooth client ended: ${it.message}") }
                    session.close()
                    sessions -= session
                }.apply { name = "bluetooth-client"; isDaemon = true }.start()
            }
        }.apply { name = "bluetooth-$machineId"; isDaemon = true }.start()
        return Closeable {
            open.set(false)
            runCatching { Os.shutdown(listener.fileDescriptor, OsConstants.SHUT_RDWR) }
            runCatching { listener.close() }
            sessions.forEach { it.close() }
            file.delete()
        }
    }

    // --- The phone's Bluetooth, shared by all machines ------------------------

    /** Android's Bluetooth broadcasts, while some machine listens. */
    private object Phone {
        private val sessions = CopyOnWriteArraySet<Session>()
        private val seeking = CopyOnWriteArraySet<Session>()
        private var receiver: BroadcastReceiver? = null
        private var scan: ScanCallback? = null
        /** When each device's advertising was last passed on, and what it was. */
        private val advertised = ConcurrentHashMap<String, Pair<Long, Int>>()
        /** Devices whose advertising says they take no connections (beacons). */
        val unconnectable: MutableSet<String> = ConcurrentHashMap.newKeySet()

        @Synchronized
        fun add(context: Context, session: Session) {
            sessions += session
            if (receiver == null) receiver = register(context)
        }

        @Synchronized
        fun remove(context: Context, session: Session) {
            sessions -= session
            seek(context, session, false)
            if (sessions.isEmpty()) {
                receiver?.let { r -> runCatching { context.unregisterReceiver(r) } }
                receiver = null
            }
        }

        /** Discovery runs while some machine wants it; Android's ends after ~12 s, so it is started again. */
        @SuppressLint("MissingPermission")
        @Synchronized
        fun seek(context: Context, session: Session, on: Boolean) {
            if (on) seeking += session else seeking -= session
            val adapter = adapter(context) ?: return
            runCatching {
                if (seeking.isNotEmpty() && !adapter.isDiscovering) adapter.startDiscovery()
                if (seeking.isEmpty() && adapter.isDiscovering) adapter.cancelDiscovery()
            }.onFailure { Log.w(TAG, "Discovery", it) }
            // Classic discovery finds LE devices too, but not what they advertise.
            runCatching {
                val scanner = adapter.bluetoothLeScanner
                if (seeking.isNotEmpty() && scan == null && scanner != null) {
                    val callback = object : ScanCallback() {
                        override fun onScanResult(type: Int, result: ScanResult) = advertising(result)
                        override fun onBatchScanResults(results: MutableList<ScanResult>) =
                            results.forEach(::advertising)
                        override fun onScanFailed(code: Int) {
                            Log.w(TAG, "LE scan failed: $code")
                            synchronized(this@Phone) { if (scan === this) scan = null }
                        }
                    }
                    scanner.startScan(null, ScanSettings.Builder()
                        .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
                    scan = callback
                }
                if (seeking.isEmpty()) {
                    scan?.let { scanner?.stopScan(it) }
                    scan = null
                    advertised.clear()
                }
            }.onFailure { Log.w(TAG, "LE scan", it) }
        }

        /** Bluetooth turned off ends the LE scan; it is started again when it is back. */
        @Synchronized
        private fun restart(context: Context, on: Boolean) {
            if (!on) {
                scan = null
            } else if (seeking.isNotEmpty()) {
                seek(context, seeking.first(), true)
            }
        }

        private fun advertising(result: ScanResult) {
            val address = result.device?.address ?: return
            if (Build.VERSION.SDK_INT >= 26) {
                if (result.isConnectable) unconnectable -= address else unconnectable += address
            }
            val now = System.currentTimeMillis()
            val record = result.scanRecord?.bytes?.contentHashCode() ?: 0
            val last = advertised[address]
            if (last != null && last.second == record && now - last.first < ADVERTISING_MS) return
            advertised[address] = now to record
            everyone { it.advertised(result) }
        }

        fun everyone(block: (Session) -> Unit) = sessions.forEach(block)

        private fun register(context: Context): BroadcastReceiver {
            val r = object : BroadcastReceiver() {
                @SuppressLint("MissingPermission")
                override fun onReceive(c: Context, intent: Intent) {
                    val device = if (Build.VERSION.SDK_INT >= 33) {
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION") intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                    }
                    if (intent.action == BluetoothAdapter.ACTION_STATE_CHANGED) {
                        when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_OFF)) {
                            BluetoothAdapter.STATE_ON -> restart(c, true)
                            BluetoothAdapter.STATE_OFF -> restart(c, false)
                        }
                    }
                    when (intent.action) {
                        BluetoothAdapter.ACTION_STATE_CHANGED, BluetoothAdapter.ACTION_SCAN_MODE_CHANGED,
                        BluetoothAdapter.ACTION_LOCAL_NAME_CHANGED, BluetoothAdapter.ACTION_DISCOVERY_STARTED,
                        -> everyone { it.sendAdapter() }
                        BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
                            everyone { it.sendAdapter() }
                            // Seeking goes on until the machine stops it.
                            if (seeking.isNotEmpty()) seek(c, seeking.first(), true)
                        }
                        BluetoothDevice.ACTION_FOUND -> device?.let { d ->
                            val rssi = intent.getShortExtra(BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE)
                            everyone { it.found(d, rssi.takeIf { r -> r != Short.MIN_VALUE }?.toInt()) }
                        }
                        BluetoothDevice.ACTION_BOND_STATE_CHANGED -> device?.let { d ->
                            val state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE)
                            everyone { it.bondChanged(d, state) }
                        }
                        BluetoothDevice.ACTION_ACL_CONNECTED -> device?.let { d ->
                            everyone { it.sendDevice(d, connected = true) }
                        }
                        BluetoothDevice.ACTION_ACL_DISCONNECTED -> device?.let { d ->
                            everyone { it.sendDevice(d, connected = false) }
                        }
                        BluetoothDevice.ACTION_NAME_CHANGED, BluetoothDevice.ACTION_CLASS_CHANGED,
                        BluetoothDevice.ACTION_UUID,
                        -> device?.let { d -> everyone { it.sendDevice(d) } }
                    }
                }
            }
            val filter = IntentFilter().apply {
                listOf(
                    BluetoothAdapter.ACTION_STATE_CHANGED, BluetoothAdapter.ACTION_SCAN_MODE_CHANGED,
                    BluetoothAdapter.ACTION_LOCAL_NAME_CHANGED, BluetoothAdapter.ACTION_DISCOVERY_STARTED,
                    BluetoothAdapter.ACTION_DISCOVERY_FINISHED, BluetoothDevice.ACTION_FOUND,
                    BluetoothDevice.ACTION_BOND_STATE_CHANGED, BluetoothDevice.ACTION_ACL_CONNECTED,
                    BluetoothDevice.ACTION_ACL_DISCONNECTED, BluetoothDevice.ACTION_NAME_CHANGED,
                    BluetoothDevice.ACTION_CLASS_CHANGED, BluetoothDevice.ACTION_UUID,
                ).forEach(::addAction)
            }
            if (Build.VERSION.SDK_INT >= 33) {
                // Android's Bluetooth app sends these, not the system, so a
                // not-exported receiver never gets them. They are protected
                // broadcasts: no other app can send them.
                context.registerReceiver(r, filter, Context.RECEIVER_EXPORTED)
            } else {
                context.registerReceiver(r, filter)
            }
            return r
        }
    }

    // --- One machine's connection ---------------------------------------------

    private class Session(
        private val context: Context,
        private val client: LocalSocket,
        private val part: HardwareReport.Part,
        private val serial: BluetoothSerial,
    ) : Closeable {
        private val portState: (Int, String) -> Unit = { port, state ->
            send(JSONObject().put("ev", "rfcomm").put("port", port).put("state", state))
        }
        private val out = client.outputStream
        private val closed = AtomicBoolean(false)
        /** Pair requests waiting for Android: address -> request id. */
        private val pairing = ConcurrentHashMap<String, Int>()
        /** GATT connections: address -> connection. */
        private val gatts = ConcurrentHashMap<String, Gatt>()

        fun run() {
            val input = client.inputStream.buffered()
            val first = readLine(input) ?: return
            // A data channel: one connection to a device's service, nothing else.
            if (first.optString("op") == "stream") return stream(first, input)
            Phone.add(context, this)
            serial.listeners += portState
            part.change { count(this, "connections") }
            var next: JSONObject? = first
            while (!closed.get()) {
                val request = next ?: readLine(input) ?: break
                next = null
                runCatching { handle(request) }.onFailure {
                    Log.w(TAG, "Bluetooth request ${request.optString("op")}", it)
                    if (request.has("id")) reply(request, "Failed", it.message ?: it.javaClass.simpleName)
                }
            }
        }

        /** The next JSON line; an empty object for one that is not JSON, null at the end. */
        private fun readLine(input: java.io.InputStream): JSONObject? {
            val line = StringBuilder()
            while (true) {
                val c = input.read()
                if (c < 0) return null
                if (c == '\n'.code) return runCatching { JSONObject(line.toString()) }.getOrDefault(JSONObject())
                if (line.length < MAX_LINE) line.append(c.toChar())
            }
        }

        /**
         * Connects to a service of a device (RFCOMM, by its UUID), answers
         * {"ok": true} or {"error": ..., "message": ...} as a line, and then
         * passes bytes both ways until either side ends. This is how the
         * machine's OBEX stand-in (obex-bridge.py) sends files.
         */
        @SuppressLint("MissingPermission")
        private fun stream(request: JSONObject, input: java.io.InputStream) {
            fun answer(error: String?, message: String? = null) {
                val json = if (error == null) JSONObject().put("ok", true)
                else JSONObject().put("error", ERROR + error).put("message", message ?: error)
                runCatching { out.write((json.toString() + "\n").toByteArray()); out.flush() }
            }
            val adapter = adapter(context) ?: return answer("NotReady", "The phone has no Bluetooth")
            if (!permitted()) return answer("NotPermitted", "Virtola may not use Bluetooth")
            val address = request.optString("address").uppercase()
            val uuid = runCatching { UUID.fromString(request.optString("uuid")) }.getOrNull()
            if (!BluetoothAdapter.checkBluetoothAddress(address) || uuid == null) {
                return answer("InvalidArguments", "Address and service needed")
            }
            runCatching { adapter.cancelDiscovery() }
            val socket = adapter.getRemoteDevice(address).createRfcommSocketToServiceRecord(uuid)
            try {
                socket.connect()
            } catch (e: Exception) {
                runCatching { socket.close() }
                part.change { count(this, "streams_failed") }
                return answer("Failed", "Could not connect to the device's service")
            }
            part.change { count(this, "streams") }
            answer(null)
            Thread {
                val buf = ByteArray(16384)
                while (true) {
                    val n = runCatching { socket.inputStream.read(buf) }.getOrDefault(-1)
                    if (n < 0) break
                    if (runCatching { out.write(buf, 0, n); out.flush() }.isFailure) break
                }
                runCatching { client.shutdownOutput() }
                runCatching { socket.close() }
            }.apply { name = "bluetooth-stream"; isDaemon = true }.start()
            val buf = ByteArray(16384)
            while (true) {
                val n = runCatching { input.read(buf) }.getOrDefault(-1)
                if (n < 0) break
                if (runCatching { socket.outputStream.write(buf, 0, n) }.isFailure) break
            }
            runCatching { socket.close() }
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            Phone.remove(context, this)
            serial.listeners -= portState
            gatts.values.forEach { it.close() }
            runCatching { client.close() }
        }

        fun send(message: JSONObject) {
            if (closed.get()) return
            runCatching { synchronized(out) { out.write((message.toString() + "\n").toByteArray()) } }
                .onFailure { close() }
        }

        fun reply(request: JSONObject, error: String? = null, message: String? = null, value: ByteArray? = null) {
            if (!request.has("id")) return
            val answer = JSONObject().put("ev", "reply").put("id", request.optInt("id"))
            if (error != null) answer.put("error", ERROR + error).put("message", message ?: error)
            if (value != null) answer.put("value", hex(value))
            send(answer)
        }

        @SuppressLint("MissingPermission")
        private fun handle(request: JSONObject) {
            val adapter = adapter(context)
            when (request.optString("op")) {
                "hello" -> sendAll()
                "discovery" -> {
                    val on = request.optBoolean("on")
                    if (on && !(permitted() && scanPermitted())) {
                        part.change { count(this, "refused") }
                        return
                    }
                    if (on) part.change { count(this, "discoveries") }
                    Phone.seek(context, this, on)
                    sendAdapter()
                }
                "pair" -> {
                    if (adapter == null) return reply(request, "NotReady", "The phone has no Bluetooth")
                    if (!permitted()) return reply(request, "NotPermitted", "Virtola may not use Bluetooth")
                    val device = remote(adapter, request) ?: return reply(request, "InvalidArguments", "No address")
                    if (device.bondState == BluetoothDevice.BOND_BONDED) return reply(request)
                    // Pairing goes better without a search running beside it.
                    runCatching { if (adapter.isDiscovering) adapter.cancelDiscovery() }
                    pairing[device.address] = request.optInt("id")
                    if (device.bondState != BluetoothDevice.BOND_BONDING && !device.createBond()) {
                        pairing.remove(device.address)
                        part.change { count(this, "pairs_failed") }
                        reply(request, "Failed", "Android did not start pairing")
                    }
                }
                "cancel_pair" -> {
                    if (adapter == null || !permitted()) return
                    remote(adapter, request)?.let { hidden(it, "cancelBondProcess") }
                }
                "remove" -> {
                    if (adapter == null) return reply(request, "NotReady", "The phone has no Bluetooth")
                    if (!permitted()) return reply(request, "NotPermitted", "Virtola may not use Bluetooth")
                    val device = remote(adapter, request) ?: return reply(request, "InvalidArguments", "No address")
                    if (device.bondState == BluetoothDevice.BOND_NONE || hidden(device, "removeBond") == true) {
                        reply(request)
                    } else {
                        openSettings()
                        reply(request, "Failed", "Remove it in the phone's Bluetooth settings")
                    }
                }
                "connect" -> {
                    if (adapter == null) return reply(request, "NotReady", "The phone has no Bluetooth")
                    if (!permitted()) return reply(request, "NotPermitted", "Virtola may not use Bluetooth")
                    val device = remote(adapter, request) ?: return reply(request, "InvalidArguments", "No address")
                    if (!overGatt(device)) {
                        // Android lets apps connect classic profiles only through its own settings.
                        openSettings()
                        return reply(request, "NotSupported", "Connect it in the phone's Bluetooth settings")
                    }
                    if (device.address in Phone.unconnectable) {
                        part.change { count(this, "gatt_failed") }
                        return reply(request, "NotSupported", "The device only advertises; it takes no connections")
                    }
                    gatts.compute(device.address) { _, old ->
                        if (old != null && !old.closed) old else Gatt(device)
                    }!!.enqueue(request)
                }
                "disconnect" -> {
                    val gatt = gatts[request.optString("address").uppercase()]
                    if (gatt != null) {
                        gatt.close()
                        return reply(request)
                    }
                    // An LE device not connected (any more) is done with.
                    val device = adapter?.let { remote(it, request) }
                    if (device == null || overGatt(device)) return reply(request)
                    openSettings()
                    reply(request, "NotSupported", "Disconnect it in the phone's Bluetooth settings")
                }
                "rfcomm_bind" -> {
                    val port = serial.port(request.optInt("port", -1))
                        ?: return reply(request, "DoesNotExist", "No such port")
                    if (!permitted()) return reply(request, "NotPermitted", "Virtola may not use Bluetooth")
                    val address = request.optString("address").uppercase()
                    if (!BluetoothAdapter.checkBluetoothAddress(address)) {
                        return reply(request, "InvalidArguments", "Not a Bluetooth address")
                    }
                    port.bind(BluetoothSerial.Binding(address, request.optInt("channel")))
                    reply(request)
                }
                "rfcomm_release" -> {
                    val port = serial.port(request.optInt("port", -1))
                        ?: return reply(request, "DoesNotExist", "No such port")
                    port.bind(null)
                    reply(request)
                }
                "rfcomm_sync" -> {
                    // The machine's bindings, after it (re)connected: all others go.
                    val bound = request.optJSONObject("ports") ?: JSONObject()
                    for (port in serial.ports) {
                        val b = bound.optJSONObject(port.number.toString())
                        val address = b?.optString("address")?.uppercase()
                        val wanted = if (address != null && BluetoothAdapter.checkBluetoothAddress(address) && allowed(context)) {
                            BluetoothSerial.Binding(address, b.optInt("channel"))
                        } else {
                            null
                        }
                        val current = port.binding
                        if (wanted?.address != current?.address || wanted?.channel != current?.channel) port.bind(wanted)
                        portState(port.number, port.state)
                    }
                }
                "gatt_read", "gatt_write", "gatt_notify" -> {
                    val gatt = gatts[request.optString("address").uppercase()]
                        ?: return reply(request, "NotConnected", "Not Connected")
                    gatt.enqueue(request)
                }
                "power" -> {
                    if (adapter == null) return reply(request, "NotReady", "The phone has no Bluetooth")
                    val on = request.optBoolean("on")
                    when {
                        on == adapter.isEnabled -> reply(request)
                        !on -> reply(request, "NotSupported", "Turn Bluetooth off on the phone")
                        !permitted() -> reply(request, "NotPermitted", "Virtola may not use Bluetooth")
                        else -> {
                            // Android asks the user; the adapter event follows.
                            start(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                            reply(request)
                        }
                    }
                }
                "discoverable" -> {
                    if (adapter == null) return reply(request, "NotReady", "The phone has no Bluetooth")
                    if (!request.optBoolean("on")) {
                        return reply(request, "NotSupported", "The phone stops being visible on its own")
                    }
                    if (!(permitted() && scanPermitted())) {
                        return reply(request, "NotPermitted", "Virtola may not use Bluetooth")
                    }
                    val seconds = request.optInt("seconds", 120).coerceIn(1, 3600)
                    start(Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
                        .putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, seconds))
                    reply(request)
                }
                else -> reply(request, "NotSupported", "Unknown request")
            }
        }

        private fun remote(adapter: BluetoothAdapter, request: JSONObject): BluetoothDevice? {
            val address = request.optString("address").uppercase()
            if (!BluetoothAdapter.checkBluetoothAddress(address)) return null
            return adapter.getRemoteDevice(address)
        }

        /** The permission, asked for now if not granted yet. */
        private fun permitted(): Boolean {
            if (allowed(context)) return true
            if (!await(permission!!)) return false
            sendAll()
            return true
        }

        private fun scanPermitted(): Boolean =
            mayScan(context) || await(if (Build.VERSION.SDK_INT >= 31) Manifest.permission.BLUETOOTH_SCAN
            else Manifest.permission.ACCESS_FINE_LOCATION)

        private fun await(asked: String): Boolean {
            if (MachineServices.hasPermission(context, asked)) return true
            MachineServices.askFor?.invoke(asked)
            val end = System.currentTimeMillis() + PERMISSION_WAIT_MS
            while (System.currentTimeMillis() < end && !closed.get()) {
                Thread.sleep(250)
                if (MachineServices.hasPermission(context, asked)) {
                    part.change { measured.put("permission", allowed(context)) }
                    return true
                }
            }
            part.change {
                count(this, "refused")
                fallback = "Virtola may not use Bluetooth"
            }
            return false
        }

        // --- What the machine is told -----------------------------------------

        @SuppressLint("MissingPermission")
        fun sendAdapter() {
            val adapter = adapter(context)
            val state = JSONObject().put("ev", "adapter").put("present", adapter != null)
            if (adapter != null) {
                val ok = allowed(context)
                state.put("powered", adapter.isEnabled)
                    .put("address", HIDDEN_ADDRESS)
                    .put("allowed", ok)
                    .put("name", if (ok) runCatching { adapter.name }.getOrNull() ?: JSONObject.NULL else JSONObject.NULL)
                val scan = mayScan(context) || Build.VERSION.SDK_INT < 31
                state.put("discovering", scan && runCatching { adapter.isDiscovering }.getOrDefault(false))
                state.put("discoverable", scan && runCatching {
                    adapter.scanMode == BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE
                }.getOrDefault(false))
                part.change { measured.put("enabled", adapter.isEnabled) }
            }
            send(state)
        }

        /** The adapter and, if allowed, the paired devices. */
        @SuppressLint("MissingPermission")
        private fun sendAll() {
            sendAdapter()
            val adapter = adapter(context) ?: return
            if (!allowed(context)) return
            runCatching { adapter.bondedDevices }.getOrNull()?.forEach { sendDevice(it) }
        }

        /** A device's LE advertising, seen while searching. */
        @SuppressLint("MissingPermission")
        fun advertised(result: ScanResult) {
            if (!allowed(context)) return
            val json = describe(result.device, rssi = result.rssi)
            // It advertises over LE, whatever Android knows of it.
            if (json.optString("type") == "unknown") json.put("type", "le")
            result.scanRecord?.let { record ->
                if (!json.has("name")) record.deviceName?.let { json.put("name", it) }
                record.manufacturerSpecificData?.let { data ->
                    if (data.size() > 0) {
                        json.put("manufacturer", JSONObject().apply {
                            for (i in 0 until data.size()) put(data.keyAt(i).toString(), hex(data.valueAt(i)))
                        })
                    }
                }
                record.serviceData?.takeIf { it.isNotEmpty() }?.let { data ->
                    json.put("service_data", JSONObject().apply {
                        data.forEach { (uuid, value) -> put(uuid.uuid.toString().lowercase(), hex(value)) }
                    })
                }
                record.serviceUuids?.takeIf { it.isNotEmpty() }?.let { uuids ->
                    val all = linkedSetOf<String>()
                    json.optJSONArray("uuids")?.let { for (i in 0 until it.length()) all += it.getString(i) }
                    uuids.forEach { all += it.uuid.toString().lowercase() }
                    json.put("uuids", JSONArray(all.toList()))
                }
                if (record.txPowerLevel != Int.MIN_VALUE) json.put("tx_power", record.txPowerLevel)
            }
            send(json)
        }

        fun found(device: BluetoothDevice, rssi: Int?) {
            part.change { count(this, "found") }
            sendDevice(device, rssi = rssi)
        }

        fun bondChanged(device: BluetoothDevice, state: Int) {
            if (state == BluetoothDevice.BOND_BONDING) return
            sendDevice(device)
            val id = pairing.remove(device.address) ?: return
            val request = JSONObject().put("id", id)
            if (state == BluetoothDevice.BOND_BONDED) {
                part.change { count(this, "pairs") }
                reply(request)
            } else {
                part.change { count(this, "pairs_failed") }
                reply(request, "AuthenticationFailed", "Pairing was refused or failed")
            }
        }

        @SuppressLint("MissingPermission")
        fun sendDevice(device: BluetoothDevice, connected: Boolean? = null, rssi: Int? = null) {
            if (!allowed(context)) return
            send(describe(device, connected, rssi))
        }

        /**
         * A GATT connection to an LE device, for this machine. Android does
         * one GATT operation at a time per connection, so a worker runs the
         * machine's requests in turn, each waiting for Android's callback.
         */
        @SuppressLint("MissingPermission")
        inner class Gatt(private val device: BluetoothDevice) : BluetoothGattCallback() {
            private val jobs = LinkedBlockingQueue<JSONObject>()
            private val done = LinkedBlockingQueue<Done>()
            private val handles = ConcurrentHashMap<Int, Any>()
            private val handleOf = IdentityHashMap<Any, Int>()
            private val ending = AtomicBoolean(false)
            @Volatile private var gatt: BluetoothGatt? = null
            @Volatile private var ready = false
            val closed get() = ending.get()

            init {
                Thread(::work).apply { name = "bluetooth-gatt"; isDaemon = true }.start()
            }

            fun enqueue(request: JSONObject) {
                if (closed) reply(request, "NotConnected", "Not Connected") else jobs.put(request)
            }

            /** Disconnects; what still waits fails. */
            fun close() {
                if (!ending.compareAndSet(false, true)) return
                gatts.remove(device.address, this)
                gatt?.let { runCatching { it.disconnect() }; runCatching { it.close() } }
                gatt = null
                done.put(Done("disconnected", disconnectStatus))
                if (ready) {
                    ready = false
                    send(JSONObject().put("ev", "services").put("address", device.address).put("services", JSONObject.NULL))
                    sendDevice(device, connected = false)
                }
            }

            private fun work() {
                while (!closed) {
                    val job = runCatching { jobs.poll(1, TimeUnit.SECONDS) }.getOrNull() ?: continue
                    runCatching { run(job) }.onFailure {
                        Log.w(TAG, "GATT ${job.optString("op")}", it)
                        reply(job, "Failed", it.message ?: it.javaClass.simpleName)
                    }
                }
                generateSequence { jobs.poll() }.forEach { reply(it, "NotConnected", "Not Connected") }
            }

            private fun run(job: JSONObject) {
                if (job.optString("op") == "connect") return connect(job)
                val g = gatt
                if (g == null || !ready) return reply(job, "NotConnected", "Not Connected")
                val attribute = handles[job.optInt("handle")]
                    ?: return reply(job, "InvalidArguments", "No such characteristic or descriptor")
                when (job.optString("op")) {
                    "gatt_read" -> {
                        val started = when (attribute) {
                            is BluetoothGattCharacteristic -> g.readCharacteristic(attribute)
                            is BluetoothGattDescriptor -> g.readDescriptor(attribute)
                            else -> false
                        }
                        answer(job, started, "read")
                    }
                    "gatt_write" -> {
                        val value = unhex(job.optString("value"))
                        val type = if (job.optString("type") == "command") {
                            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                        } else {
                            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                        }
                        answer(job, write(g, attribute, value, type), "write")
                    }
                    "gatt_notify" -> {
                        val c = attribute as? BluetoothGattCharacteristic
                            ?: return reply(job, "InvalidArguments", "Not a characteristic")
                        val on = job.optBoolean("on")
                        if (!g.setCharacteristicNotification(c, on)) {
                            return reply(job, "Failed", "Android did not start notifications")
                        }
                        val cccd = c.getDescriptor(CCCD) ?: return reply(job)
                        val value = when {
                            !on -> BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
                            c.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0 ->
                                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                            else -> BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                        }
                        answer(job, write(g, cccd, value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT), "write")
                    }
                    else -> reply(job, "NotSupported", "Unknown request")
                }
            }

            private fun connect(job: JSONObject) {
                if (ready) return reply(job)
                done.clear()
                val g = device.connectGatt(context, false, this, BluetoothDevice.TRANSPORT_LE)
                    ?: return failed(job, "Android did not connect")
                gatt = g
                val connected = await("connected", CONNECT_MS)
                if (connected?.kind != "connected" || connected.status != BluetoothGatt.GATT_SUCCESS) {
                    Log.d(TAG, "GATT connection failed: ${connected?.kind} ${connected?.status ?: "timeout"}")
                    return failed(job, "Could not connect to the device")
                }
                if (g.requestMtu(MTU)) await("mtu", MTU_MS)
                if (!g.discoverServices()) return failed(job, "Android did not look for services")
                val found = await("services", GATT_MS)
                if (found?.kind != "services" || found.status != BluetoothGatt.GATT_SUCCESS) {
                    return failed(job, "Could not get the device's services")
                }
                send(services(g))
                ready = true
                part.change { count(this, "gatt") }
                sendDevice(device, connected = true)
                reply(job)
            }

            private fun failed(job: JSONObject, message: String) {
                part.change { count(this, "gatt_failed") }
                close()
                reply(job, "Failed", message)
            }

            private var mtu = 23
            @Volatile private var disconnectStatus = BluetoothGatt.GATT_FAILURE

            /** The services event; numbers the characteristics and descriptors (their handles). */
            private fun services(g: BluetoothGatt): JSONObject {
                var next = 1
                handles.clear()
                synchronized(handleOf) { handleOf.clear() }
                val list = JSONArray()
                for (service in g.services) {
                    val chars = JSONArray()
                    val s = JSONObject().put("handle", next++).put("uuid", service.uuid.toString())
                        .put("primary", service.type == BluetoothGattService.SERVICE_TYPE_PRIMARY)
                        .put("characteristics", chars)
                    for (c in service.characteristics) {
                        val descriptors = JSONArray()
                        val handle = number(c, next++)
                        chars.put(JSONObject().put("handle", handle).put("uuid", c.uuid.toString())
                            .put("properties", c.properties).put("descriptors", descriptors))
                        for (d in c.descriptors) {
                            descriptors.put(JSONObject().put("handle", number(d, next++)).put("uuid", d.uuid.toString()))
                        }
                    }
                    list.put(s)
                }
                return JSONObject().put("ev", "services").put("address", device.address).put("mtu", mtu)
                    .put("services", list)
            }

            private fun number(attribute: Any, handle: Int): Int {
                handles[handle] = attribute
                synchronized(handleOf) { handleOf[attribute] = handle }
                return handle
            }

            private fun write(g: BluetoothGatt, attribute: Any, value: ByteArray, type: Int): Boolean =
                if (Build.VERSION.SDK_INT >= 33) {
                    when (attribute) {
                        is BluetoothGattCharacteristic ->
                            g.writeCharacteristic(attribute, value, type) == BluetoothStatusCodes.SUCCESS
                        is BluetoothGattDescriptor -> g.writeDescriptor(attribute, value) == BluetoothStatusCodes.SUCCESS
                        else -> false
                    }
                } else {
                    @Suppress("DEPRECATION")
                    when (attribute) {
                        is BluetoothGattCharacteristic -> {
                            attribute.writeType = type
                            attribute.value = value
                            g.writeCharacteristic(attribute)
                        }
                        is BluetoothGattDescriptor -> {
                            attribute.value = value
                            g.writeDescriptor(attribute)
                        }
                        else -> false
                    }
                }

            /** Waits for the callback of an operation Android [started], and answers the machine. */
            private fun answer(job: JSONObject, started: Boolean, kind: String) {
                if (!started) return reply(job, "Failed", "Android did not start it")
                val result = await(kind, GATT_MS)
                when {
                    result == null -> reply(job, "Failed", "The device did not answer")
                    result.kind == "disconnected" -> reply(job, "NotConnected", "Not Connected")
                    result.status != BluetoothGatt.GATT_SUCCESS -> {
                        val (name, message) = gattError(result.status)
                        reply(job, name, message)
                    }
                    else -> reply(job, value = if (kind == "read") result.value ?: ByteArray(0) else null)
                }
            }

            /** The callback of the operation running, or disconnection; null after [ms]. */
            private fun await(kind: String, ms: Long): Done? {
                val end = System.currentTimeMillis() + ms
                while (true) {
                    val left = end - System.currentTimeMillis()
                    if (left <= 0) return null
                    val next = done.poll(left, TimeUnit.MILLISECONDS) ?: return null
                    if (next.kind == kind || next.kind == "disconnected") return next
                }
            }

            // --- Android's callbacks ------------------------------------------

            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, state: Int) {
                if (state == BluetoothGatt.STATE_CONNECTED) {
                    done.put(Done("connected", status))
                } else if (state == BluetoothGatt.STATE_DISCONNECTED) {
                    disconnectStatus = status
                    close()
                }
            }

            override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
                if (status == BluetoothGatt.GATT_SUCCESS) this.mtu = mtu
                done.put(Done("mtu", status))
            }

            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                done.put(Done("services", status))
            }

            override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray,
                                              status: Int) {
                done.put(Done("read", status, value))
            }

            @Deprecated("Android 12 and before")
            override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
                @Suppress("DEPRECATION")
                done.put(Done("read", status, c.value))
            }

            override fun onDescriptorRead(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int, value: ByteArray) {
                done.put(Done("read", status, value))
            }

            @Deprecated("Android 12 and before")
            override fun onDescriptorRead(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
                @Suppress("DEPRECATION")
                done.put(Done("read", status, d.value))
            }

            override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
                done.put(Done("write", status))
            }

            override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
                done.put(Done("write", status))
            }

            override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
                changed(c, value)
            }

            @Deprecated("Android 12 and before")
            override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
                @Suppress("DEPRECATION")
                changed(c, c.value ?: return)
            }

            private fun changed(c: BluetoothGattCharacteristic, value: ByteArray) {
                val handle = synchronized(handleOf) { handleOf[c] } ?: return
                send(JSONObject().put("ev", "value").put("address", device.address).put("handle", handle)
                    .put("value", hex(value)))
            }
        }

        /** What Android called back with. */
        class Done(val kind: String, val status: Int, val value: ByteArray? = null)

        private fun openSettings() = start(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))

        private fun start(intent: Intent) {
            runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                .onFailure { Log.w(TAG, "Cannot open ${intent.action}", it) }
        }
    }

    /** A device for the machine (bluetooth-bridge.py's "device" event). */
    @SuppressLint("MissingPermission")
    internal fun describe(device: BluetoothDevice, connected: Boolean? = null, rssi: Int? = null): JSONObject {
        val json = JSONObject().put("ev", "device").put("address", device.address)
        runCatching { device.name }.getOrNull()?.let { json.put("name", it) }
        runCatching { device.bluetoothClass }.getOrNull()?.let { json.put("class", it.hashCode()) }
        json.put("type", when (runCatching { device.type }.getOrDefault(BluetoothDevice.DEVICE_TYPE_UNKNOWN)) {
            BluetoothDevice.DEVICE_TYPE_CLASSIC -> "classic"
            BluetoothDevice.DEVICE_TYPE_LE -> "le"
            BluetoothDevice.DEVICE_TYPE_DUAL -> "dual"
            else -> "unknown"
        })
        json.put("bonded", runCatching { device.bondState == BluetoothDevice.BOND_BONDED }.getOrDefault(false))
        (connected ?: hidden(device, "isConnected") as? Boolean)?.let { json.put("connected", it) }
        rssi?.let { json.put("rssi", it) }
        runCatching { device.uuids }.getOrNull()?.let { uuids ->
            json.put("uuids", JSONArray(uuids.map { it.uuid.toString().lowercase() }.distinct()))
        }
        return json
    }

    /**
     * Whether "connect" means GATT: Android lets apps connect only LE
     * devices themselves. Devices seen only in LE advertising are often of
     * unknown type to Android; classic ones it knows from discovery.
     */
    @SuppressLint("MissingPermission")
    private fun overGatt(device: BluetoothDevice) =
        when (runCatching { device.type }.getOrDefault(BluetoothDevice.DEVICE_TYPE_UNKNOWN)) {
            BluetoothDevice.DEVICE_TYPE_LE, BluetoothDevice.DEVICE_TYPE_UNKNOWN -> true
            else -> false
        }

    /** BlueZ's error for a GATT status (Bluetooth Core, Vol 3, Part F, 3.4.1.1). */
    internal fun gattError(status: Int): Pair<String, String> = when (status) {
        BluetoothGatt.GATT_READ_NOT_PERMITTED -> "NotPermitted" to "Read not permitted"
        BluetoothGatt.GATT_WRITE_NOT_PERMITTED -> "NotPermitted" to "Write not permitted"
        BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION, BluetoothGatt.GATT_INSUFFICIENT_ENCRYPTION,
        GATT_INSUFFICIENT_AUTHORIZATION,
        ->
            "NotAuthorized" to "Not authorized (pair the device first)"
        BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED -> "NotSupported" to "Not supported by the device"
        BluetoothGatt.GATT_INVALID_OFFSET -> "InvalidOffset" to "Invalid offset"
        BluetoothGatt.GATT_INVALID_ATTRIBUTE_LENGTH -> "InvalidValueLength" to "Invalid value length"
        else -> "Failed" to "GATT error $status"
    }

    internal fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }

    /** Hex to bytes; what is not hex is left out. */
    internal fun unhex(text: String): ByteArray {
        val clean = text.filter { it.isDigit() || it.lowercaseChar() in 'a'..'f' }
        return ByteArray(clean.length / 2) { clean.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    /** One of BluetoothDevice's methods apps may call but the SDK does not show; null if it fails. */
    private fun hidden(device: BluetoothDevice, method: String): Any? = runCatching {
        BluetoothDevice::class.java.getMethod(method).invoke(device)
    }.onFailure { Log.d(TAG, "$method: ${it.message}") }.getOrNull()

    private fun count(part: HardwareReport.Part, key: String) {
        part.runtime.put(key, part.runtime.optInt(key) + 1)
    }
}
