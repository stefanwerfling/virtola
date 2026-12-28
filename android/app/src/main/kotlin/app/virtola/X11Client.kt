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
 * changed (DAMAGE), map keysyms to keycodes and share the clipboard (text
 * in the CLIPBOARD selection, change notifications via XFIXES).
 *
 * Requests may come from any thread; [onDamage] and [onClipboard] are called
 * on the reader thread.
 */
class X11Client private constructor(
    private val socket: LocalSocket,
    private val input: DataInputStream,
    private val output: OutputStream,
    /** False: only the monitor properties ([watchLayout]), no input, damage or clipboard. */
    private val desktop: Boolean,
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

    // Clipboard
    private val atoms = HashMap<String, Int>()
    private var clipWindow = 0
    private var fixesEvent = -1
    /** UTF-8 text this client owns the CLIPBOARD selection with, if any. */
    @Volatile private var offered: ByteArray? = null
    /** Latest clipboard text from either side, kept when its X owner quits. */
    @Volatile private var latest: String? = null
    /** Sequence number of the pending GetProperty for fetched clipboard text. */
    private var propertyRequest = -1

    /** The screen changed inside x, y, width, height (a bounding box that grows). */
    @Volatile var onDamage: ((Int, Int, Int, Int) -> Unit)? = null
    /** Text another X client put on the clipboard. */
    @Volatile var onClipboard: ((String) -> Unit)? = null
    @Volatile var onClosed: (() -> Unit)? = null
    /** The text of _VIRTOLA_LAYOUT, now and whenever it changes ([watchLayout]). */
    @Volatile var onLayout: ((String) -> Unit)? = null

    // Monitors (native/xserver/android.patch: hw/vfb/InitOutput.c)
    private var outputsAtom = 0
    private var layoutAtom = 0
    /** Sequence number of the pending GetProperty for the layout. */
    @Volatile private var layoutRequest = -1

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
        if (!desktop) return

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
            // DamageCreate on the root window, level ReportBoundingBox: an
            // event whenever the changed area grows, with that area.
            request(
                le(16).put(opcode.toByte()).put(1).putShort(4)
                    .putInt(damage).putInt(root).put(2).put(0).put(0).put(0),
            )
        }
        setupClipboard()
    }

    /** Starts reading events; call once after connecting. */
    fun startEvents() {
        Thread {
            val buf = ByteArray(32)
            try {
                while (true) {
                    input.readFully(buf)
                    val type = buf[0].toInt() and 0x7f
                    when (type) {
                        1 -> {
                            val extra = ByteArray(le(buf).getInt(4) * 4).also { input.readFully(it) }
                            onReply(buf + extra)
                        }
                        damageEvent -> le(buf).let { e ->
                            onDamage?.invoke(
                                e.getShort(16).toInt(), e.getShort(18).toInt(),
                                e.getShort(20).toInt() and 0xffff, e.getShort(22).toInt() and 0xffff,
                            )
                        }
                        fixesEvent -> onSelectionOwner(le(buf))
                        PROPERTY_NOTIFY -> if (le(buf).getInt(8) == layoutAtom && layoutAtom != 0) requestLayout()
                        SELECTION_REQUEST -> onSelectionRequest(le(buf))
                        SELECTION_NOTIFY -> onSelectionNotify(le(buf))
                    }
                }
            } catch (_: IOException) {
                onClosed?.invoke()
            }
        }.apply { name = "x11-events"; isDaemon = true }.start()
    }

    /** Whether the server reports changes ([onDamage]); otherwise poll. */
    val reportsDamage get() = damage != 0

    /** Sequence number of the request [damageSubtract] waits for; -1 if none. */
    private var syncRequest = -1 // guarded by [synced]
    private val synced = Object()

    /**
     * Marks all damage as handled, so the next change sends a new event, and
     * returns once the server did that: drawing until then raises no event
     * when it stays inside the reported area, so the caller must read the
     * screen only afterwards. Gives up waiting after [SYNC_TIMEOUT_MS].
     */
    fun damageSubtract() {
        if (damage == 0) return
        synchronized(synced) {
            request(le(16).put(damageOpcode.toByte()).put(3).putShort(4).putInt(damage).putInt(0).putInt(0))
            // GetInputFocus: its reply comes after the server handled the subtract.
            syncRequest = request(le(4).put(43).put(0).putShort(1))
            val until = android.os.SystemClock.uptimeMillis() + SYNC_TIMEOUT_MS
            while (syncRequest != -1) {
                val left = until - android.os.SystemClock.uptimeMillis()
                if (left <= 0) {
                    syncRequest = -1
                    break
                }
                synced.wait(left)
            }
        }
    }

    // --- Input -------------------------------------------------------------

    /** When the pointer was last moved (uptime ms), 0 if never. */
    @Volatile var movedAt = 0L
        private set

    fun motion(x: Int, y: Int) {
        fakeInput(MOTION, 0, x, y)
        movedAt = android.os.SystemClock.uptimeMillis()
    }
    /** Moves the pointer by [dx], [dy] from where it is, across all monitors. */
    fun moveBy(dx: Int, dy: Int) {
        // XTEST: a motion with detail True is relative.
        fakeInput(MOTION, 1, dx.coerceIn(-32768, 32767), dy.coerceIn(-32768, 32767))
        movedAt = android.os.SystemClock.uptimeMillis()
    }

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

    // --- Monitors ------------------------------------------------------------

    /**
     * Reports _VIRTOLA_LAYOUT (where each monitor is on the screen) to
     * [onLayout], now and when it changes. Call before [startEvents].
     */
    fun watchLayout() {
        outputsAtom = internAtom("_VIRTOLA_OUTPUTS")
        layoutAtom = internAtom("_VIRTOLA_LAYOUT")
        // ChangeWindowAttributes of the root: event mask PropertyChange.
        request(le(16).put(2).put(0).putShort(4).putInt(root).putInt(0x800).putInt(0x400000))
        requestLayout()
    }

    /** Tells the X server which monitors there are (lines as hw/vfb/InitOutput.c reads them). */
    fun setOutputs(text: String) {
        check(outputsAtom != 0) { "watchLayout first" }
        changeProperty(root, outputsAtom, ATOM_STRING, 8, text.toByteArray(Charsets.UTF_8))
    }

    private fun requestLayout() {
        // GetProperty of the root, not deleted, any type, up to 16 KiB.
        layoutRequest = request(
            le(24).put(20).put(0).putShort(6).putInt(root).putInt(layoutAtom)
                .putInt(0).putInt(0).putInt(4096),
        )
    }

    // --- Clipboard ---------------------------------------------------------

    private fun setupClipboard() {
        for (name in CLIP_ATOMS) atoms[name] = internAtom(name)
        // An unmapped InputOnly window to own selections and receive data.
        clipWindow = newId()
        request(
            le(32).put(1).put(0).putShort(8).putInt(clipWindow).putInt(root)
                .putShort(0).putShort(0).putShort(1).putShort(1) // x, y, width, height
                .putShort(0).putShort(2) // border, class InputOnly
                .putInt(0).putInt(0), // visual: parent's, no attributes
        )
        queryExtension("XFIXES")?.let { (opcode, firstEvent) ->
            // XFixesQueryVersion must come first.
            request(le(12).put(opcode.toByte()).put(0).putShort(3).putInt(5).putInt(0))
            readReply()
            fixesEvent = firstEvent
            // XFixesSelectSelectionInput: tell us when the CLIPBOARD owner
            // changes, its window is destroyed or its client quits.
            request(
                le(16).put(opcode.toByte()).put(2).putShort(4)
                    .putInt(clipWindow).putInt(atom("CLIPBOARD")).putInt(7),
            )
        }
    }

    /**
     * Makes [text] the X clipboard, as if copied in a Linux app. Returns false
     * if it is too large to hand out in one piece.
     */
    fun offerClipboard(text: String): Boolean {
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_CLIPBOARD_BYTES) return false
        latest = text
        offered = bytes
        // SetSelectionOwner, time CurrentTime.
        request(le(16).put(22).put(0).putShort(4).putInt(clipWindow).putInt(atom("CLIPBOARD")).putInt(0))
        return true
    }

    private fun atom(name: String) = atoms.getValue(name)

    /** Another client took the clipboard: ask it for the text. */
    private fun onSelectionOwner(e: ByteBuffer) {
        val owner = e.getInt(8)
        if (owner == clipWindow) return
        if (owner == 0) {
            // The app that copied quit, which empties the X clipboard; keep
            // the text pasteable, as Android still has it.
            latest?.let(::offerClipboard)
            return
        }
        offered = null
        convertSelection(atom("UTF8_STRING"))
    }

    private fun convertSelection(target: Int) {
        request(
            le(24).put(24).put(0).putShort(6).putInt(clipWindow).putInt(atom("CLIPBOARD"))
                .putInt(target).putInt(atom(CLIP_PROPERTY)).putInt(0),
        )
    }

    /** The owner stored the text in our window's property (or refused). */
    private fun onSelectionNotify(e: ByteBuffer) {
        val target = e.getInt(16)
        val property = e.getInt(20)
        if (property == 0) {
            // Old apps only know Latin-1 STRING.
            if (target == atom("UTF8_STRING")) convertSelection(ATOM_STRING)
            return
        }
        // GetProperty, delete afterwards, any type, up to MAX_CLIPBOARD_BYTES.
        propertyRequest = request(
            le(24).put(20).put(1).putShort(6).putInt(clipWindow).putInt(property)
                .putInt(0).putInt(0).putInt(MAX_CLIPBOARD_BYTES / 4),
        )
    }

    private fun onReply(reply: ByteArray) {
        val b = le(reply)
        // Under the lock: damageSubtract holds it from sending until it waits.
        synchronized(synced) {
            if ((b.getShort(2).toInt() and 0xffff) == syncRequest) {
                syncRequest = -1
                synced.notifyAll()
                return
            }
        }
        if ((b.getShort(2).toInt() and 0xffff) == layoutRequest) {
            layoutRequest = -1
            val length = b.getInt(16).coerceIn(0, reply.size - 32)
            onLayout?.invoke(if (reply[1].toInt() == 8) String(reply, 32, length, Charsets.ISO_8859_1) else "")
            return
        }
        if ((b.getShort(2).toInt() and 0xffff) != propertyRequest) return
        propertyRequest = -1
        val type = b.getInt(8)
        val format = reply[1].toInt() and 0xff
        // INCR: the owner wants to send it in pieces; too large, not supported.
        if (format != 8 || type == atom("INCR")) return
        val length = b.getInt(16).coerceIn(0, reply.size - 32)
        val charset = if (type == ATOM_STRING) Charsets.ISO_8859_1 else Charsets.UTF_8
        val text = String(reply, 32, length, charset)
        latest = text
        onClipboard?.invoke(text)
    }

    /** Another client pastes our text: store it on its window and tell it. */
    private fun onSelectionRequest(e: ByteBuffer) {
        val time = e.getInt(4)
        val requestor = e.getInt(12)
        val selection = e.getInt(16)
        val target = e.getInt(20)
        val property = e.getInt(24).takeIf { it != 0 } ?: target // obsolete clients
        val text = offered
        val stored = when {
            text == null || selection != atom("CLIPBOARD") -> false
            target == atom("TARGETS") -> {
                val targets = TEXT_TARGETS.map(::atom) + atom("TARGETS") + ATOM_STRING
                val data = le(targets.size * 4).apply { targets.forEach { putInt(it) } }.array()
                changeProperty(requestor, property, ATOM_ATOM, 32, data)
                true
            }
            target == ATOM_STRING -> {
                val latin1 = String(text, Charsets.UTF_8).toByteArray(Charsets.ISO_8859_1)
                changeProperty(requestor, property, ATOM_STRING, 8, latin1)
                true
            }
            target in TEXT_TARGETS.map(::atom) -> {
                changeProperty(requestor, property, atom("UTF8_STRING"), 8, text)
                true
            }
            else -> false
        }
        // SendEvent SelectionNotify to the requestor; property None means refused.
        request(
            le(44).put(25).put(0).putShort(11).putInt(requestor).putInt(0)
                .put(SELECTION_NOTIFY.toByte()).put(0).putShort(0)
                .putInt(time).putInt(requestor).putInt(selection).putInt(target)
                .putInt(if (stored) property else 0),
        )
    }

    private fun changeProperty(window: Int, property: Int, type: Int, format: Int, data: ByteArray) {
        val len = 24 + pad4(data.size)
        request(
            le(len).put(18).put(0).putShort((len / 4).toShort()) // mode Replace
                .putInt(window).putInt(property).putInt(type)
                .put(format.toByte()).put(0).put(0).put(0)
                .putInt(data.size / (format / 8)).put(data),
        )
    }

    // --- Protocol helpers --------------------------------------------------

    private fun internAtom(name: String): Int {
        val bytes = name.toByteArray()
        val len = 8 + pad4(bytes.size)
        request(le(len).put(16).put(0).putShort((len / 4).toShort()).putShort(bytes.size.toShort()).putShort(0).put(bytes))
        return le(readReply()).getInt(8)
    }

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
    /** Returns the request's sequence number, as replies carry it (16 bits). */
    @Synchronized
    private fun request(buf: ByteBuffer): Int {
        seq++
        output.write(buf.array())
        output.flush()
        return seq and 0xffff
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
        private const val SYNC_TIMEOUT_MS = 100L
        private const val PROPERTY_NOTIFY = 28
        private const val SELECTION_REQUEST = 30
        private const val SELECTION_NOTIFY = 31
        private const val ATOM_ATOM = 4
        private const val ATOM_STRING = 31
        private const val CLIP_PROPERTY = "VIRTOLA_CLIPBOARD"
        /** Text formats offered besides Latin-1 STRING, all sent as UTF-8. */
        private val TEXT_TARGETS = listOf("UTF8_STRING", "TEXT", "text/plain;charset=utf-8", "text/plain")
        private val CLIP_ATOMS = TEXT_TARGETS + listOf("CLIPBOARD", "TARGETS", "INCR", CLIP_PROPERTY)

        /**
         * Without BIG-REQUESTS a request is at most 256 KiB; larger text would
         * need the INCR protocol.
         */
        private const val MAX_CLIPBOARD_BYTES = 256 * 1024 - 64

        private fun le(size: Int): ByteBuffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
        private fun le(bytes: ByteArray): ByteBuffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        private fun pad4(n: Int) = (n + 3) and 3.inv()

        /** [desktop] false: a connection only for the monitor properties. */
        fun connect(socketPath: String, desktop: Boolean = true): X11Client {
            val socket = LocalSocket()
            socket.connect(LocalSocketAddress(socketPath, LocalSocketAddress.Namespace.FILESYSTEM))
            val client = X11Client(socket, DataInputStream(socket.inputStream.buffered()), socket.outputStream, desktop)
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
