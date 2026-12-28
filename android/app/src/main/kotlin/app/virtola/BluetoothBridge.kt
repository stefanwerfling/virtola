package app.virtola

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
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
import java.util.concurrent.CopyOnWriteArraySet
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
 * the user. Sound and input from Bluetooth devices reach the machine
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

        override fun started() {
            val adapter = adapter(machine.context)
            part.change {
                backend = if (adapter != null) "android" else "none"
                fallback = if (adapter == null) "the phone has no Bluetooth" else null
                measured.put("adapter", adapter != null)
                measured.put("enabled", adapter?.isEnabled ?: false)
                measured.put("permission", allowed(machine.context))
                listOf("connections", "discoveries", "found", "pairs", "pairs_failed", "refused").forEach {
                    runtime.put(it, 0)
                }
            }
            server = runCatching { serve(machine.context, machine.id, File(machine.rootfs, SOCKET), part) }
                .onFailure { Log.w(TAG, "No Bluetooth for ${machine.id}", it) }.getOrNull()
        }

        override fun close() {
            server?.close()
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

    private fun serve(context: Context, machineId: String, file: File, part: HardwareReport.Part): Closeable {
        file.delete()
        val listener = LocalSocket(LocalSocket.SOCKET_STREAM)
        listener.bind(LocalSocketAddress(file.path, LocalSocketAddress.Namespace.FILESYSTEM))
        val server = LocalServerSocket(listener.fileDescriptor)
        val open = AtomicBoolean(true)
        val sessions = CopyOnWriteArraySet<Session>()
        Thread {
            while (open.get()) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                val session = Session(context.applicationContext, client, part)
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
    ) : Closeable {
        private val out = client.outputStream
        private val closed = AtomicBoolean(false)
        /** Pair requests waiting for Android: address -> request id. */
        private val pairing = java.util.concurrent.ConcurrentHashMap<String, Int>()

        fun run() {
            Phone.add(context, this)
            part.change { count(this, "connections") }
            val input = client.inputStream.buffered()
            val line = StringBuilder()
            while (!closed.get()) {
                val c = input.read()
                if (c < 0) break
                if (c != '\n'.code) {
                    if (line.length < MAX_LINE) line.append(c.toChar())
                    continue
                }
                val request = runCatching { JSONObject(line.toString()) }.getOrNull()
                line.setLength(0)
                if (request != null) {
                    runCatching { handle(request) }.onFailure {
                        Log.w(TAG, "Bluetooth request ${request.optString("op")}", it)
                        if (request.has("id")) reply(request, "Failed", it.message ?: it.javaClass.simpleName)
                    }
                }
            }
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            Phone.remove(context, this)
            runCatching { client.close() }
        }

        private fun send(message: JSONObject) {
            if (closed.get()) return
            runCatching { synchronized(out) { out.write((message.toString() + "\n").toByteArray()) } }
                .onFailure { close() }
        }

        private fun reply(request: JSONObject, error: String? = null, message: String? = null) {
            if (!request.has("id")) return
            val answer = JSONObject().put("ev", "reply").put("id", request.optInt("id"))
            if (error != null) answer.put("error", ERROR + error).put("message", message ?: error)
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
                "connect", "disconnect" -> {
                    // Android lets apps connect classic profiles only through its own settings.
                    openSettings()
                    val what = if (request.optString("op") == "connect") "Connect" else "Disconnect"
                    reply(request, "NotSupported", "$what it in the phone's Bluetooth settings")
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

    /** One of BluetoothDevice's methods apps may call but the SDK does not show; null if it fails. */
    private fun hidden(device: BluetoothDevice, method: String): Any? = runCatching {
        BluetoothDevice::class.java.getMethod(method).invoke(device)
    }.onFailure { Log.d(TAG, "$method: ${it.message}") }.getOrNull()

    private fun count(part: HardwareReport.Part, key: String) {
        part.runtime.put(key, part.runtime.optInt(key) + 1)
    }
}
