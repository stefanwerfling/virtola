package app.virtola

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * Pairs a Wii Remote with the phone, which Android's own pairing dialog
 * cannot do.
 *
 * A Wii Remote uses legacy PIN pairing, and its PIN is not text: when it is
 * made discoverable with 1 and 2, the PIN is its own Bluetooth address, the
 * six bytes in reverse order (with the red sync button it would be the
 * phone's address, which Android hides from apps). Nobody can type that, but
 * an app may answer the pairing request with any bytes
 * ([BluetoothDevice.setPin]). So this searches for a Wii Remote, bonds with
 * it and answers its PIN request itself; the ordered pairing broadcast is
 * aborted so that Android's dialog does not show.
 *
 * Once bonded, Android's HID host connects it and the kernel's hid-wiimote
 * driver makes it an input device ("Nintendo Wii Remote"), which
 * [GamepadBridge] lends to machines. A remote paired this way does not wake
 * the phone by itself: press 1 and 2 (or any button) to connect it again.
 *
 * A remote that is already bonded is not searched for: while connected it
 * is not discoverable, so the search could only time out. The session then
 * ends with [Outcome.ALREADY_PAIRED] and says whether it is connected, unless
 * the user asks to pair another one.
 *
 * One [Session] at a time, on the main thread.
 */
object WiiRemotePairing {
    private const val TAG = "VirtolaWiiPairing"

    /** A Wii Remote is discoverable for about 20 s after 1 and 2; give the user time to press them. */
    private const val SEARCH_MS = 60_000L
    private const val BOND_MS = 30_000L

    /** Wii Remote (RVL-CNT-01) and Wii Remote Plus (RVL-CNT-01-TR). */
    private const val NAME_PREFIX = "Nintendo RVL-CNT-01"

    /** Its class of device, without the service bits: peripheral, joystick. */
    private const val DEVICE_CLASS = 0x0504

    /** BluetoothDevice.PAIRING_VARIANT_PIN. */
    private const val VARIANT_PIN = 0

    /** What a session ends with; [key] as the app's UI names it (WiiPairingOutcome). */
    enum class Outcome(val key: String) {
        PAIRED("paired"), NOT_FOUND("notFound"), FAILED("failed"), CANCELLED("cancelled"),
        NO_BLUETOOTH("noBluetooth"), BLUETOOTH_OFF("bluetoothOff"), ALREADY_PAIRED("alreadyPaired"),
    }

    /** How a session ended: the remote's name, and for [Outcome.ALREADY_PAIRED] whether it is connected (null: unknown). */
    data class Result(val outcome: Outcome, val name: String? = null, val connected: Boolean? = null)

    /** The PIN a Wii Remote made discoverable with 1 and 2 expects: its address, bytes reversed. */
    fun pinFor(address: String): ByteArray {
        val bytes = address.split(':').map { it.toInt(16).toByte() }
        require(bytes.size == 6) { "not a Bluetooth address: $address" }
        return bytes.reversed().toByteArray()
    }

    fun isWiiRemote(name: String?, deviceClass: Int?): Boolean =
        name?.startsWith(NAME_PREFIX) == true || (name == null && deviceClass == DEVICE_CLASS)

    private var current: Session? = null

    /**
     * Starts pairing; [done] gets how it ended. With [another], bonded remotes
     * are ignored and a new one is searched for. A running session is cancelled.
     */
    fun start(context: Context, another: Boolean = false, done: (Result) -> Unit) {
        current?.finish(Outcome.CANCELLED)
        current = Session(context.applicationContext, another, done).also { it.start() }
    }

    fun cancel() {
        current?.finish(Outcome.CANCELLED)
    }

    @SuppressLint("MissingPermission") // MainActivity asks before starting.
    class Session internal constructor(
        private val context: Context,
        private val another: Boolean,
        private val done: (Result) -> Unit,
    ) {
        private val main = Handler(Looper.getMainLooper())
        private val adapter: BluetoothAdapter? =
            context.getSystemService(BluetoothManager::class.java)?.adapter
        private var remote: BluetoothDevice? = null
        private var receiver: BroadcastReceiver? = null
        private var finished = false
        private var connected: Boolean? = null
        private val timeout = Runnable { finish(if (remote == null) Outcome.NOT_FOUND else Outcome.FAILED) }

        internal fun start() {
            val adapter = adapter ?: return finish(Outcome.NO_BLUETOOTH)
            if (!adapter.isEnabled) return finish(Outcome.BLUETOOTH_OFF)
            if (!another) {
                val bonded = adapter.bondedDevices.orEmpty()
                    .filter { isWiiRemote(it.name, it.bluetoothClass?.deviceClass) }
                if (bonded.isNotEmpty()) {
                    // A connected one first: that is the one the user is holding.
                    val states = bonded.associateWith { isConnected(it) }
                    remote = bonded.firstOrNull { states[it] == true } ?: bonded.first()
                    connected = states[remote]
                    Log.i(TAG, "Already paired: ${remote?.address}, connected: $connected")
                    return finish(Outcome.ALREADY_PAIRED)
                }
            }
            receiver = register()
            if (!adapter.startDiscovery()) return finish(Outcome.FAILED)
            main.postDelayed(timeout, SEARCH_MS)
            Log.i(TAG, "Searching for a Wii Remote")
        }

        /** BluetoothDevice.isConnected() is not public API; null where it cannot be called. */
        private fun isConnected(device: BluetoothDevice): Boolean? = runCatching {
            BluetoothDevice::class.java.getMethod("isConnected").invoke(device) as Boolean
        }.onFailure { Log.w(TAG, "isConnected unavailable", it) }.getOrNull()

        private fun found(device: BluetoothDevice, name: String?, deviceClass: Int?) {
            if (remote != null || !isWiiRemote(name, deviceClass)) return
            remote = device
            Log.i(TAG, "Found ${name ?: "a Wii Remote"} (${device.address}), bonding")
            adapter?.cancelDiscovery()
            main.removeCallbacks(timeout)
            main.postDelayed(timeout, BOND_MS)
            // Paired before: Android connects it by itself.
            if (device.bondState == BluetoothDevice.BOND_BONDED) return finish(Outcome.PAIRED)
            if (!device.createBond()) finish(Outcome.FAILED)
        }

        private fun pinRequested(device: BluetoothDevice, variant: Int, receiver: BroadcastReceiver) {
            if (device.address != remote?.address) return
            if (variant != VARIANT_PIN) {
                Log.w(TAG, "Pairing variant $variant, not a PIN; leaving it to Android")
                return
            }
            val answered = runCatching { device.setPin(pinFor(device.address)) }
                .onFailure { Log.w(TAG, "setPin failed", it) }.getOrDefault(false)
            Log.i(TAG, "Answered the PIN request: $answered")
            // Keep Android's PIN dialog away; it could only fail.
            if (answered && receiver.isOrderedBroadcast) receiver.abortBroadcast()
        }

        private fun bondChanged(device: BluetoothDevice, state: Int, previous: Int) {
            if (device.address != remote?.address) return
            when {
                state == BluetoothDevice.BOND_BONDED -> finish(Outcome.PAIRED)
                state == BluetoothDevice.BOND_NONE && previous == BluetoothDevice.BOND_BONDING ->
                    finish(Outcome.FAILED)
            }
        }

        internal fun finish(outcome: Outcome) {
            if (finished) return
            finished = true
            main.removeCallbacks(timeout)
            receiver?.let { runCatching { context.unregisterReceiver(it) } }
            receiver = null
            if (outcome != Outcome.PAIRED && remote == null) runCatching { adapter?.cancelDiscovery() }
            if (current === this) current = null
            val name = remote?.let { runCatching { it.name }.getOrNull() }
            Log.i(TAG, "Done: $outcome")
            done(Result(outcome, name, connected))
        }

        private fun register(): BroadcastReceiver {
            val r = object : BroadcastReceiver() {
                override fun onReceive(c: Context, intent: Intent) {
                    if (finished) return
                    val device = if (Build.VERSION.SDK_INT >= 33) {
                        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION") intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                    }
                    when (intent.action) {
                        BluetoothDevice.ACTION_FOUND -> device?.let { d ->
                            val deviceClass = if (Build.VERSION.SDK_INT >= 33) {
                                intent.getParcelableExtra(
                                    BluetoothDevice.EXTRA_CLASS,
                                    android.bluetooth.BluetoothClass::class.java,
                                )
                            } else {
                                @Suppress("DEPRECATION") intent.getParcelableExtra(BluetoothDevice.EXTRA_CLASS)
                            }
                            found(d, intent.getStringExtra(BluetoothDevice.EXTRA_NAME) ?: d.name, deviceClass?.deviceClass)
                        }
                        BluetoothAdapter.ACTION_DISCOVERY_FINISHED ->
                            // Keep searching until a remote turns up or the time is over.
                            if (remote == null) adapter?.startDiscovery()
                        BluetoothDevice.ACTION_PAIRING_REQUEST -> device?.let { d ->
                            pinRequested(d, intent.getIntExtra(BluetoothDevice.EXTRA_PAIRING_VARIANT, -1), this)
                        }
                        BluetoothDevice.ACTION_BOND_STATE_CHANGED -> device?.let { d ->
                            bondChanged(
                                d,
                                intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE),
                                intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.BOND_NONE),
                            )
                        }
                    }
                }
            }
            val filter = IntentFilter().apply {
                addAction(BluetoothDevice.ACTION_FOUND)
                addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
                addAction(BluetoothDevice.ACTION_PAIRING_REQUEST)
                addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
                // Before Android Settings' receiver, which shows the PIN dialog.
                priority = IntentFilter.SYSTEM_HIGH_PRIORITY - 1
            }
            if (Build.VERSION.SDK_INT >= 33) {
                // Sent by Android's Bluetooth app (see BluetoothBridge).
                context.registerReceiver(r, filter, Context.RECEIVER_EXPORTED)
            } else {
                context.registerReceiver(r, filter)
            }
            return r
        }
    }
}
