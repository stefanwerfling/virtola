package app.virtola

import android.content.Context
import android.hardware.input.InputManager
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Handler
import android.os.Looper
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * Lends the game controllers paired with the phone to machines, as Linux
 * evdev devices (see native/gamepad/virtola-gamepad.c).
 *
 * Android runs the controllers' drivers (Xbox, PlayStation, Switch, Wii) and
 * gives the app only their key and motion events, while the machine's desktop
 * is on screen. Each controller gets a slot and with it a placeholder file in
 * the folder bound over /dev/input (event100 for slot 0, ...); a program that
 * opens one gets a Unix socket to the app, which writes the controller's input
 * there as struct input_event records, laid out as an Xbox 360 pad's so that
 * SDL (and most else) maps it by itself. udev is off for SDL in machines
 * (SDL_JOYSTICK_DISABLE_UDEV): it watches /dev/input instead, so controllers
 * can come and go while a program runs.
 *
 * A Wii Remote alone is held sideways (its D-pad steers, 2 and 1 are the
 * right-hand buttons); its Nunchuk or Classic Controller, separate devices in
 * Linux, join its slot. Its motion sensors and pointer are left out.
 *
 * Controllers that Android does not see are read by Virtola itself and take
 * a slot as an [External] one: Wii Remotes on a DolphinBar ([DolphinBar]).
 * Their input reaches machines whatever is on screen.
 */
object GamepadBridge : MachineServiceType {
    override val id = "gamepad"

    private const val TAG = "VirtolaGamepad"

    /** Relative to the root filesystem (SOCKET_PATH in virtola-gamepad.c). */
    private const val SOCKET = "tmp/virtola-gamepad.sock"
    const val GUEST_DIR = "/dev/input"
    /** Slot 0 is /dev/input/event100 (FIRST_EVENT in virtola-gamepad.c). */
    private const val FIRST_EVENT = 100
    private const val MAX_SLOTS = 8

    // Linux input event types and codes (linux/input-event-codes.h).
    internal const val EV_SYN = 0
    internal const val EV_KEY = 1
    internal const val EV_ABS = 3
    internal const val SYN_REPORT = 0
    internal const val BTN_SOUTH = 0x130
    internal const val BTN_EAST = 0x131
    internal const val BTN_NORTH = 0x133
    internal const val BTN_WEST = 0x134
    internal const val BTN_TL = 0x136
    internal const val BTN_TR = 0x137
    internal const val BTN_SELECT = 0x13a
    internal const val BTN_START = 0x13b
    internal const val BTN_MODE = 0x13c
    internal const val BTN_THUMBL = 0x13d
    internal const val BTN_THUMBR = 0x13e
    internal const val ABS_X = 0x00
    internal const val ABS_Y = 0x01
    internal const val ABS_Z = 0x02
    internal const val ABS_RX = 0x03
    internal const val ABS_RY = 0x04
    internal const val ABS_RZ = 0x05
    internal const val ABS_HAT0X = 0x10
    internal const val ABS_HAT0Y = 0x11

    /** Every key and axis of the pad, for controllers whose whole state is sent at once ([External]). */
    internal val PAD_KEYS = intArrayOf(
        BTN_SOUTH, BTN_EAST, BTN_NORTH, BTN_WEST, BTN_TL, BTN_TR,
        BTN_SELECT, BTN_START, BTN_MODE, BTN_THUMBL, BTN_THUMBR,
    )
    internal val PAD_AXES = intArrayOf(ABS_X, ABS_Y, ABS_Z, ABS_RX, ABS_RY, ABS_RZ, ABS_HAT0X, ABS_HAT0Y)

    private const val STICK_MAX = 32767
    private const val TRIGGER_MAX = 255

    /** Android's gamepad keys as the Xbox 360 pad's buttons (or trigger / hat axes). */
    private val KEYS = mapOf(
        KeyEvent.KEYCODE_BUTTON_A to BTN_SOUTH,
        KeyEvent.KEYCODE_BUTTON_B to BTN_EAST,
        KeyEvent.KEYCODE_BUTTON_X to BTN_NORTH,
        KeyEvent.KEYCODE_BUTTON_Y to BTN_WEST,
        KeyEvent.KEYCODE_BUTTON_L1 to BTN_TL,
        KeyEvent.KEYCODE_BUTTON_R1 to BTN_TR,
        KeyEvent.KEYCODE_BUTTON_SELECT to BTN_SELECT,
        KeyEvent.KEYCODE_BUTTON_START to BTN_START,
        KeyEvent.KEYCODE_BUTTON_MODE to BTN_MODE,
        KeyEvent.KEYCODE_BUTTON_THUMBL to BTN_THUMBL,
        KeyEvent.KEYCODE_BUTTON_THUMBR to BTN_THUMBR,
    )

    /**
     * A Wii Remote held sideways. Linux's hid-wiimote reports 1 and 2 as
     * BTN_1/BTN_2 (Android: BUTTON_2/BUTTON_3), + and - as KEY_NEXT/KEY_PREVIOUS.
     */
    private val WII_SIDEWAYS_KEYS = mapOf(
        KeyEvent.KEYCODE_BUTTON_3 to BTN_SOUTH, // 2
        KeyEvent.KEYCODE_BUTTON_2 to BTN_EAST, // 1
        KeyEvent.KEYCODE_BUTTON_A to BTN_NORTH,
        KeyEvent.KEYCODE_BUTTON_B to BTN_TR,
        KeyEvent.KEYCODE_MEDIA_NEXT to BTN_START, // +
        KeyEvent.KEYCODE_MEDIA_PREVIOUS to BTN_SELECT, // -
        KeyEvent.KEYCODE_BUTTON_MODE to BTN_MODE, // Home
    )
    /** Held upright (with a Nunchuk): its D-pad as it is, 1 and 2 as extra buttons. */
    private val WII_UPRIGHT_KEYS = mapOf(
        KeyEvent.KEYCODE_BUTTON_A to BTN_SOUTH,
        KeyEvent.KEYCODE_BUTTON_B to BTN_TR,
        KeyEvent.KEYCODE_BUTTON_2 to BTN_WEST, // 1
        KeyEvent.KEYCODE_BUTTON_3 to BTN_NORTH, // 2
        KeyEvent.KEYCODE_MEDIA_NEXT to BTN_START,
        KeyEvent.KEYCODE_MEDIA_PREVIOUS to BTN_SELECT,
        KeyEvent.KEYCODE_BUTTON_MODE to BTN_MODE,
    )
    /** The Nunchuk's C and Z (hid-wiimote: BTN_C, BTN_Z). */
    private val NUNCHUK_KEYS = mapOf(
        KeyEvent.KEYCODE_BUTTON_C to BTN_EAST,
        KeyEvent.KEYCODE_BUTTON_Z to BTN_TL,
    )

    private const val WII_REMOTE = "Nintendo Wii Remote"

    /** One controller, possibly of several Android devices (a Wii Remote and its extension). */
    private class Slot(val index: Int, val external: Boolean = false) {
        val devices = mutableSetOf<Int>()
        var wii = false
        var extension = false
        val keys = HashMap<Int, Int>()
        val axes = HashMap<Int, Int>()
        val clients = mutableListOf<LocalSocket>()
    }

    private class Machine(val id: String, val dir: File)

    private val lock = Any()
    private val slots = arrayOfNulls<Slot>(MAX_SLOTS)
    private val machines = mutableMapOf<String, Machine>()
    private var listener: InputManager.InputDeviceListener? = null
    private val logged = mutableSetOf<String>()

    fun inputDir(context: Context, id: String) = File(context.filesDir, "machines/$id/input")

    override fun open(machine: MachineServiceContext): MachineService = object : MachineService {
        private val dir = inputDir(machine.context, machine.id)
        private var server: java.io.Closeable? = null

        init {
            dir.mkdirs()
            dir.listFiles()?.forEach { it.delete() }
        }

        override val binds = listOf(ContainerRuntime.Bind(dir.path, GUEST_DIR))

        // SDL would ask udev, which a machine does not have, and find nothing.
        override fun boot(boot: MachineService.Boot) = mapOf("SDL_JOYSTICK_DISABLE_UDEV" to "1")

        override fun started() {
            server = serve(File(machine.rootfs, SOCKET))
            val app = machine.context.applicationContext
            val first = synchronized(lock) {
                machines[machine.id] = Machine(machine.id, dir)
                (listener == null).also { if (it) register(app) }
            }
            Handler(Looper.getMainLooper()).post {
                scan(app)
                if (first) DolphinBar.start(app)
            }
            machine.report.part(id).change {
                backend = "evdev"
                fallback = null
                measured.put("devices", GUEST_DIR + "/event" + FIRST_EVENT + "..")
            }
        }

        override fun close() {
            server?.close()
            val last = synchronized(lock) {
                machines.remove(machine.id)
                machines.isEmpty()
            }
            // Outside the lock: DolphinBar's threads give their slots back.
            if (last) DolphinBar.stop(machine.context.applicationContext)
            synchronized(lock) {
                if (machines.isEmpty()) {
                    val im = machine.context.applicationContext.getSystemService(InputManager::class.java)
                    listener?.let { im.unregisterInputDeviceListener(it) }
                    listener = null
                    for (i in slots.indices) slots[i]?.let { drop(it) }
                    slots.fill(null)
                }
            }
            dir.listFiles()?.forEach { it.delete() }
        }
    }

    // --- Controllers -------------------------------------------------------

    private fun isController(device: InputDevice): Boolean {
        if (device.isVirtual) return false
        val name = device.name ?: ""
        // A Wii Remote's sensors and pointer are devices of their own.
        if (name.startsWith(WII_REMOTE) &&
            (name.contains("Accelerometer") || name.contains("IR") || name.contains("Motion Plus"))
        ) return false
        val s = device.sources
        return s and InputDevice.SOURCE_GAMEPAD == InputDevice.SOURCE_GAMEPAD ||
            s and InputDevice.SOURCE_JOYSTICK == InputDevice.SOURCE_JOYSTICK
    }

    private fun register(context: Context) {
        val im = context.getSystemService(InputManager::class.java)
        val l = object : InputManager.InputDeviceListener {
            override fun onInputDeviceAdded(deviceId: Int) = scan(context)
            override fun onInputDeviceRemoved(deviceId: Int) = scan(context)
            override fun onInputDeviceChanged(deviceId: Int) = scan(context)
        }
        im.registerInputDeviceListener(l, Handler(Looper.getMainLooper()))
        listener = l
    }

    /** Gives every connected controller a slot and frees those of the gone ones. */
    private fun scan(context: Context) {
        val im = context.getSystemService(InputManager::class.java)
        val present: List<InputDevice> = im.inputDeviceIds.toList()
            .mapNotNull { deviceId: Int -> im.getInputDevice(deviceId) }
            .filter { isController(it) }
        synchronized(lock) {
            val ids = present.map { d -> d.id }.toSet()
            for (slot in slots.filterNotNull().filter { !it.external }) {
                slot.devices.retainAll(ids)
                if (slot.devices.isEmpty()) {
                    drop(slot)
                    slots[slot.index] = null
                    Log.i(TAG, "Controller ${slot.index} gone")
                }
            }
            for (device in present.sortedBy { d -> d.id }) {
                if (slots.any { it != null && device.id in it.devices }) continue
                val name = device.name ?: ""
                val extension = name.startsWith(WII_REMOTE) && name != WII_REMOTE
                if (extension) {
                    // A Nunchuk or Classic Controller joins the first remote without one.
                    val remote = slots.firstOrNull { it != null && it.wii && !it.extension }
                    if (remote != null) {
                        remote.devices += device.id
                        remote.extension = true
                        Log.i(TAG, "$name joins controller ${remote.index}")
                        continue
                    }
                }
                val free = slots.indexOfFirst { it == null }
                if (free < 0) continue
                slots[free] = Slot(free).also {
                    it.devices += device.id
                    it.wii = name.startsWith(WII_REMOTE)
                    it.extension = extension
                }
                Log.i(TAG, "Controller $free: $name (${device.descriptor.take(8)})")
            }
            placeholders()
        }
    }

    /** Placeholders for SDL's scan and inotify watch, in every machine. Under [lock]. */
    private fun placeholders() {
        for (m in machines.values) {
            for (i in 0 until MAX_SLOTS) {
                val file = File(m.dir, "event${FIRST_EVENT + i}")
                if (slots[i] != null) { if (!file.exists()) file.createNewFile() } else file.delete()
            }
        }
    }

    /** A slot held by a controller Virtola reads itself; [index] is its player number from 0. */
    class External internal constructor(val index: Int, internal val slot: Any)

    /** Takes a free slot for [name], or null if there is none (or no machine runs). */
    fun attach(name: String): External? = synchronized(lock) {
        if (machines.isEmpty()) return null
        val free = slots.indexOfFirst { it == null }
        if (free < 0) return null
        val slot = Slot(free, external = true)
        slots[free] = slot
        placeholders()
        Log.i(TAG, "Controller $free: $name")
        External(free, slot)
    }

    /** The controller's whole state ([PAD_KEYS] and [PAD_AXES]); only changes reach programs. */
    fun update(controller: External, events: List<IntArray>) {
        synchronized(lock) {
            val slot = slots[controller.index]?.takeIf { it === controller.slot } ?: return
            send(slot, events)
        }
    }

    fun detach(controller: External) {
        synchronized(lock) {
            val slot = slots[controller.index]?.takeIf { it === controller.slot } ?: return
            drop(slot)
            slots[controller.index] = null
            placeholders()
            Log.i(TAG, "Controller ${controller.index} gone")
        }
    }

    private fun drop(slot: Slot) {
        slot.clients.forEach { runCatching { it.close() } }
        slot.clients.clear()
    }

    private fun slotOf(deviceId: Int): Slot? = slots.firstOrNull { it != null && deviceId in it.devices }

    // --- Input from the desktop ----------------------------------------------

    /** A key from the desktop showing a machine; true if it was a controller's. */
    fun key(e: KeyEvent): Boolean {
        val device = e.device ?: return false
        if (!isController(device)) return false
        if (e.action == KeyEvent.ACTION_MULTIPLE || e.repeatCount > 0) return true
        val value = if (e.action == KeyEvent.ACTION_DOWN) 1 else 0
        synchronized(lock) {
            val slot = slotOf(device.id) ?: return true
            val name = device.name ?: ""
            val events = ArrayList<IntArray>()
            val wiiRemote = name == WII_REMOTE
            val sideways = wiiRemote && !slot.extension
            val code = when {
                name.startsWith(WII_REMOTE) && !wiiRemote -> NUNCHUK_KEYS[e.keyCode] ?: KEYS[e.keyCode]
                sideways -> WII_SIDEWAYS_KEYS[e.keyCode]
                wiiRemote -> WII_UPRIGHT_KEYS[e.keyCode]
                else -> KEYS[e.keyCode]
            }
            if (code != null) {
                events += intArrayOf(EV_KEY, code, value)
            } else {
                when (e.keyCode) {
                    KeyEvent.KEYCODE_BUTTON_L2 -> events += intArrayOf(EV_ABS, ABS_Z, value * TRIGGER_MAX)
                    KeyEvent.KEYCODE_BUTTON_R2 -> events += intArrayOf(EV_ABS, ABS_RZ, value * TRIGGER_MAX)
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                        // Held sideways, the remote's up points left.
                        val k = if (!sideways) e.keyCode else when (e.keyCode) {
                            KeyEvent.KEYCODE_DPAD_UP -> KeyEvent.KEYCODE_DPAD_LEFT
                            KeyEvent.KEYCODE_DPAD_DOWN -> KeyEvent.KEYCODE_DPAD_RIGHT
                            KeyEvent.KEYCODE_DPAD_LEFT -> KeyEvent.KEYCODE_DPAD_DOWN
                            else -> KeyEvent.KEYCODE_DPAD_UP
                        }
                        val (axis, dir) = when (k) {
                            KeyEvent.KEYCODE_DPAD_LEFT -> ABS_HAT0X to -1
                            KeyEvent.KEYCODE_DPAD_RIGHT -> ABS_HAT0X to 1
                            KeyEvent.KEYCODE_DPAD_UP -> ABS_HAT0Y to -1
                            else -> ABS_HAT0Y to 1
                        }
                        val now = slot.axes[axis] ?: 0
                        val next = if (value == 1) dir else if (now == dir) 0 else now
                        events += intArrayOf(EV_ABS, axis, next)
                    }
                    else -> {
                        if (logged.add("$name/${e.keyCode}")) {
                            Log.i(TAG, "Unmapped key ${KeyEvent.keyCodeToString(e.keyCode)} of $name")
                        }
                        return true
                    }
                }
            }
            send(slot, events)
        }
        return true
    }

    /** A motion event from the desktop; true if it was a controller's. */
    fun motion(e: MotionEvent): Boolean {
        if (!e.isFromSource(InputDevice.SOURCE_JOYSTICK) || e.action != MotionEvent.ACTION_MOVE) return false
        val device = e.device ?: return false
        if (!isController(device)) return false
        synchronized(lock) {
            val slot = slotOf(device.id) ?: return true
            val events = ArrayList<IntArray>()
            fun has(axis: Int) = device.getMotionRange(axis, InputDevice.SOURCE_JOYSTICK) != null
            fun stick(code: Int, axis: Int) {
                events += intArrayOf(EV_ABS, code, (e.getAxisValue(axis).coerceIn(-1f, 1f) * STICK_MAX).roundToInt())
            }
            fun trigger(code: Int, vararg axes: Int) {
                val axis = axes.firstOrNull { has(it) } ?: return
                events += intArrayOf(EV_ABS, code, (e.getAxisValue(axis).coerceIn(0f, 1f) * TRIGGER_MAX).roundToInt())
            }
            if (has(MotionEvent.AXIS_X)) stick(ABS_X, MotionEvent.AXIS_X)
            if (has(MotionEvent.AXIS_Y)) stick(ABS_Y, MotionEvent.AXIS_Y)
            // The right stick: Z/RZ on most controllers, RX/RY on some.
            if (has(MotionEvent.AXIS_Z) && has(MotionEvent.AXIS_RZ)) {
                stick(ABS_RX, MotionEvent.AXIS_Z)
                stick(ABS_RY, MotionEvent.AXIS_RZ)
            } else if (has(MotionEvent.AXIS_RX) && has(MotionEvent.AXIS_RY)) {
                stick(ABS_RX, MotionEvent.AXIS_RX)
                stick(ABS_RY, MotionEvent.AXIS_RY)
            }
            trigger(ABS_Z, MotionEvent.AXIS_LTRIGGER, MotionEvent.AXIS_BRAKE)
            trigger(ABS_RZ, MotionEvent.AXIS_RTRIGGER, MotionEvent.AXIS_GAS)
            if (has(MotionEvent.AXIS_HAT_X)) events += intArrayOf(EV_ABS, ABS_HAT0X, e.getAxisValue(MotionEvent.AXIS_HAT_X).roundToInt())
            if (has(MotionEvent.AXIS_HAT_Y)) events += intArrayOf(EV_ABS, ABS_HAT0Y, e.getAxisValue(MotionEvent.AXIS_HAT_Y).roundToInt())
            send(slot, events)
        }
        return true
    }

    /** Records [events] in the slot's state and writes the changed ones to its programs. */
    private fun send(slot: Slot, events: List<IntArray>) {
        val changed = events.filter { (type, code, value) ->
            val state = if (type == EV_KEY) slot.keys else slot.axes
            (state.put(code, value) ?: 0) != value
        }
        if (changed.isEmpty() || slot.clients.isEmpty()) return
        val bytes = encode(changed)
        slot.clients.removeAll { client -> !write(client, bytes) }
    }

    private fun encode(events: List<IntArray>): ByteArray {
        val buffer = ByteBuffer.allocate((events.size + 1) * 24).order(ByteOrder.LITTLE_ENDIAN)
        val now = System.currentTimeMillis()
        for ((type, code, value) in events + listOf(intArrayOf(EV_SYN, SYN_REPORT, 0))) {
            buffer.putLong(now / 1000).putLong(now % 1000 * 1000)
            buffer.putShort(type.toShort()).putShort(code.toShort()).putInt(value)
        }
        return buffer.array()
    }

    /**
     * Writes without blocking the UI thread: a program that does not read
     * loses events once its socket is full. False if the program is gone.
     */
    private fun write(client: LocalSocket, bytes: ByteArray): Boolean = try {
        var off = 0
        while (off < bytes.size) off += Os.write(client.fileDescriptor, bytes, off, bytes.size - off)
        true
    } catch (e: ErrnoException) {
        if (e.errno == OsConstants.EAGAIN) true else { runCatching { client.close() }; false }
    }

    // --- Programs in the machine ----------------------------------------------

    private fun serve(file: File): java.io.Closeable {
        file.delete()
        val socket = LocalSocket(LocalSocket.SOCKET_STREAM)
        socket.bind(LocalSocketAddress(file.path, LocalSocketAddress.Namespace.FILESYSTEM))
        val server = LocalServerSocket(socket.fileDescriptor)
        val open = AtomicBoolean(true)
        Thread {
            while (open.get()) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                runCatching { attach(client) }.onFailure {
                    Log.d(TAG, "Controller request failed: ${it.message}")
                    runCatching { client.close() }
                }
            }
        }.apply { name = "gamepad-server"; isDaemon = true }.start()
        return java.io.Closeable {
            open.set(false)
            runCatching { Os.shutdown(socket.fileDescriptor, OsConstants.SHUT_RDWR) }
            runCatching { socket.close() }
            file.delete()
        }
    }

    /** "OPEN <slot>\n": "OK\n" and the controller's state, or "ERR ...\n". */
    private fun attach(client: LocalSocket) {
        client.soTimeout = 2000
        val input = client.inputStream
        val line = StringBuilder()
        while (line.length < 32) {
            val c = input.read()
            if (c < 0 || c == '\n'.code) break
            line.append(c.toChar())
        }
        val index = line.removePrefix("OPEN ").toString().trim().toIntOrNull()
        synchronized(lock) {
            val slot = index?.takeIf { it in 0 until MAX_SLOTS }?.let { slots[it] }
            if (slot == null) {
                client.outputStream.write("ERR no controller ${line}\n".toByteArray())
                client.close()
                return
            }
            client.outputStream.write("OK\n".toByteArray())
            val fd = client.fileDescriptor
            Os.fcntlInt(fd, OsConstants.F_SETFL, Os.fcntlInt(fd, OsConstants.F_GETFL, 0) or OsConstants.O_NONBLOCK)
            val state = slot.keys.map { (code, value) -> intArrayOf(EV_KEY, code, value) } +
                slot.axes.map { (code, value) -> intArrayOf(EV_ABS, code, value) }
            if (state.isEmpty() || write(client, encode(state))) slot.clients += client
        }
    }
}
