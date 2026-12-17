package app.virtola

import android.net.LocalSocket
import android.net.LocalSocketAddress
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Minimal X11 protocol client over the server's Unix socket. It only does
 * what the desktop view needs: inject input (XTEST), learn when the screen
 * changed (DAMAGE) and map keysyms to keycodes.
 *
 * Requests may come from any thread; [onDamage] is called on the reader thread.
 */
class X11Client private constructor(
    private val socket: LocalSocket,
    private val input: DataInputStream,
    private val output: OutputStream,
) : AutoCloseable {

    var root = 0
        private set
    private var idBase = 0
    private var idMask = 0
    private var nextId = 1
    private var minKeycode = 8
    private var maxKeycode = 255
    private var seq = 0
    private var xtestOpcode = 0
    private var damageOpcode = 0
    private var damageEvent = -1
    private var damage = 0

    /** keysym -> (keycode, shift needed). */
    private val keymap = HashMap<Int, Pair<Int, Boolean>>()
    private var keysymsPerKeycode = 2
    private val spareKeycodes = ArrayDeque<Int>()
    /** Spare keycode -> keysym currently mapped onto it. */
    private val spareInUse = HashMap<Int, Int>()

    @Volatile var onDamage: (() -> Unit)? = null
    @Volatile var onClosed: (() -> Unit)? = null

    private fun setup() {
        val req = le(12)
            .put('l'.code.toByte()).put(0)
            .putShort(11).putShort(0)
            .putShort(0).putShort(0).putShort(0)
        output.write(req.array())
        output.flush()

        val head = ByteArray(8).also { input.readFully(it) }
        val extra = ByteArray(le(head).getShort(6).toInt() and 0xffff shl 2)
            .also { input.readFully(it) }
        if (head[0].toInt() != 1) {
            val reason = String(extra, 0, head[1].toInt() and 0xff)
            throw IOException("X server refused connection: $reason")
        }
        val b = le(extra)
        idBase = b.getInt(4)
        idMask = b.getInt(8)
        val vendorLen = b.getShort(16).toInt() and 0xffff
        val formats = b.get(21).toInt() and 0xff
        minKeycode = b.get(26).toInt() and 0xff
        maxKeycode = b.get(27).toInt() and 0xff
        val screenOffset = 32 + pad4(vendorLen) + formats * 8
        root = b.getInt(screenOffset)

        xtestOpcode = queryExtension("XTEST")?.first
            ?: throw IOException("X server has no XTEST extension")
        loadKeymap()

        queryExtension("DAMAGE")?.let { (opcode, firstEvent) ->
            damageOpcode = opcode
            damageEvent = firstEvent
            // DamageQueryVersion must come first.
            request(le(12).put(opcode.toByte()).put(0).putShort(3).putInt(1).putInt(1))
            readReply()
            damage = newId()
            // DamageCreate on the root window, level ReportNonEmpty.
            request(
                le(16).put(opcode.toByte()).put(1).putShort(4)
                    .putInt(damage).putInt(root).put(3).put(0).put(0).put(0),
            )
        }
    }

    /** Starts reading events; call once after connecting. */
    fun startEvents() {
        Thread {
            val buf = ByteArray(32)
            try {
                while (true) {
                    input.readFully(buf)
                    val type = buf[0].toInt() and 0x7f
                    if (type == 1) {
                        // Reply (we only expect none here): skip additional data.
                        val extra = le(buf).getInt(4) * 4
                        if (extra > 0) input.readFully(ByteArray(extra))
                    } else if (type == damageEvent) {
                        onDamage?.invoke()
                    }
                }
            } catch (_: IOException) {
                onClosed?.invoke()
            }
        }.apply { name = "x11-events"; isDaemon = true }.start()
    }

    /** Marks all damage as handled, so the next change sends a new event. */
    fun damageSubtract() {
        if (damage == 0) return
        request(le(16).put(damageOpcode.toByte()).put(3).putShort(4).putInt(damage).putInt(0).putInt(0))
    }

    // --- Input -------------------------------------------------------------

    fun motion(x: Int, y: Int) = fakeInput(MOTION, 0, x, y)
    fun button(button: Int, down: Boolean) = fakeInput(if (down) BUTTON_PRESS else BUTTON_RELEASE, button)
    fun key(keycode: Int, down: Boolean) = fakeInput(if (down) KEY_PRESS else KEY_RELEASE, keycode)

    /** Keycode for [keysym] and whether Shift is needed; maps a spare keycode if missing. */
    @Synchronized
    fun keycodeFor(keysym: Int): Pair<Int, Boolean>? {
        keymap[keysym]?.let { return it }
        val code = spareKeycodes.removeFirstOrNull() ?: return null
        spareInUse.remove(code)?.let { keymap.remove(it) }
        // ChangeKeyboardMapping: put the keysym on every level of the spare key.
        val n = keysymsPerKeycode
        val req = le(8 + 4 * n).put(100).put(1).putShort((2 + n).toShort())
            .put(code.toByte()).put(n.toByte()).putShort(0)
        repeat(n) { req.putInt(keysym) }
        request(req)
        keymap[keysym] = code to false
        // Recycle spare keys: the oldest mapping is replaced when they run out.
        spareInUse[code] = keysym
        spareKeycodes.addLast(code)
        return code to false
    }

    private fun fakeInput(type: Int, detail: Int, x: Int = 0, y: Int = 0) {
        request(
            le(36).put(xtestOpcode.toByte()).put(2).putShort(9)
                .put(type.toByte()).put(detail.toByte()).putShort(0)
                .putInt(0) // time: now
                .putInt(root)
                .putInt(0).putInt(0) // unused
                .putShort(x.toShort()).putShort(y.toShort()),
            // The remaining 8 bytes (unused, device id 0) stay zero.
        )
    }

    // --- Protocol helpers --------------------------------------------------

    private fun queryExtension(name: String): Pair<Int, Int>? {
        val bytes = name.toByteArray()
        val len = 8 + pad4(bytes.size)
        val req = le(len).put(98).put(0).putShort((len / 4).toShort())
            .putShort(bytes.size.toShort()).putShort(0).put(bytes)
        request(req)
        val reply = readReply()
        if (reply[8].toInt() == 0) return null
        return (reply[9].toInt() and 0xff) to (reply[10].toInt() and 0xff)
    }

    private fun loadKeymap() {
        val count = maxKeycode - minKeycode + 1
        request(le(8).put(101).put(0).putShort(2).put(minKeycode.toByte()).put(count.toByte()).putShort(0))
        val reply = readReply()
        val n = reply[1].toInt() and 0xff
        keysymsPerKeycode = n
        val syms = le(reply)
        for (i in 0 until count) {
            val code = minKeycode + i
            val base = 32 + i * n * 4
            var empty = true
            for (level in 0 until minOf(n, 2)) {
                val sym = syms.getInt(base + level * 4)
                if (sym != 0) {
                    empty = false
                    keymap.putIfAbsent(sym, code to (level == 1))
                }
            }
            for (level in 2 until n) if (syms.getInt(base + level * 4) != 0) empty = false
            if (empty) spareKeycodes.addLast(code)
        }
    }

    /** Reads until the reply to the last request; events in between are dropped. */
    private fun readReply(): ByteArray {
        val head = ByteArray(32)
        while (true) {
            input.readFully(head)
            when (head[0].toInt() and 0x7f) {
                0 -> throw IOException("X error ${head[1].toInt() and 0xff} for request ${head[10].toInt() and 0xff}")
                1 -> {
                    val extra = ByteArray(le(head).getInt(4) * 4).also { input.readFully(it) }
                    return head + extra
                }
            }
        }
    }

    /** Sends the whole buffer: unwritten trailing bytes are the request's zero padding. */
    @Synchronized
    private fun request(buf: ByteBuffer) {
        seq++
        output.write(buf.array())
        output.flush()
    }

    private fun newId(): Int = idBase or (nextId++ and idMask)

    override fun close() {
        runCatching { socket.close() }
    }

    companion object {
        private const val KEY_PRESS = 2
        private const val KEY_RELEASE = 3
        private const val BUTTON_PRESS = 4
        private const val BUTTON_RELEASE = 5
        private const val MOTION = 6
        private const val SETUP_TIMEOUT_MS = 5000

        private fun le(size: Int): ByteBuffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
        private fun le(bytes: ByteArray): ByteBuffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        private fun pad4(n: Int) = (n + 3) and 3.inv()

        fun connect(socketPath: String): X11Client {
            val socket = LocalSocket()
            socket.connect(LocalSocketAddress(socketPath, LocalSocketAddress.Namespace.FILESYSTEM))
            val client = X11Client(socket, DataInputStream(socket.inputStream.buffered()), socket.outputStream)
            try {
                // A server that never answers must not block the caller forever.
                socket.soTimeout = SETUP_TIMEOUT_MS
                client.setup()
                socket.soTimeout = 0
            } catch (e: Exception) {
                client.close()
                throw e
            }
            return client
        }
    }
}
