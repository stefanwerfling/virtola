package app.virtola

import kotlin.math.roundToInt

/**
 * Speaks a Wii Remote's HID protocol (https://wiibrew.org/wiki/Wiimote)
 * over a link that carries its reports without the Bluetooth HID header, as
 * a DolphinBar does: input reports start with their ID (0x20, 0x30, ...),
 * output reports go out as the ID followed by the payload.
 *
 * It lights the player's LED, sets up a Nunchuk or Classic Controller
 * (the unencrypted way), makes the remote report continuously and turns its
 * reports into the state of an Xbox 360 pad for [GamepadBridge], mapped as
 * GamepadBridge maps Linux's hid-wiimote: a remote alone is held sideways,
 * with a Nunchuk upright, and a Classic Controller is a pad of its own.
 * Motion sensors and the pointer are left out.
 *
 * [send] writes one output report and says whether it went out; [pad] gets
 * the pad's whole state after every input report. Not thread-safe: one
 * thread feeds a remote.
 */
class WiiRemote(
    private val player: Int,
    private val send: (ByteArray) -> Boolean,
    private val pad: (List<IntArray>) -> Unit,
) {
    enum class Extension { NONE, NUNCHUK, CLASSIC, UNSUPPORTED }

    /** What is plugged into the remote; null while that is being found out. */
    var extension: Extension? = null
        private set

    private enum class Step { IDLE, INIT_1, INIT_2, READ_ID }
    private var step = Step.IDLE

    /** Lights the player's LED and asks for the remote's status, which starts the rest. */
    fun start(): Boolean = send(byteArrayOf(LEDS, leds(player))) && requestStatus()

    fun requestStatus(): Boolean = send(byteArrayOf(STATUS_REQUEST, 0))

    /** One input report, starting with its ID. */
    fun report(r: ByteArray) {
        if (r.isEmpty()) return
        when (r[0].u()) {
            STATUS -> if (r.size >= 4) status(r[3].u() and 0x02 != 0)
            ACK -> if (r.size >= 5) ack(r[3].u(), r[4].u())
            READ_DATA -> if (r.size >= 6) readData(r)
            in 0x30..0x37 -> if (r.size >= 3) data(r)
        }
    }

    /**
     * The remote sends a status report when asked and when an extension is
     * plugged in or pulled out; it then stops sending data until it is
     * told the reporting mode again.
     */
    private fun status(plugged: Boolean) {
        if (!plugged) {
            step = Step.IDLE
            extension = Extension.NONE
            reportingMode()
        } else if (extension == null || extension == Extension.NONE) {
            extension = null
            // Writing 0x55 to 0xA400F0 and 0x00 to 0xA400FB turns the
            // extension on without encryption.
            step = Step.INIT_1
            writeRegister(0xA400F0, 0x55)
        } else if (step == Step.IDLE) {
            reportingMode()
        }
    }

    private fun ack(report: Int, error: Int) {
        if (report != WRITE_MEMORY.toInt()) return
        when {
            step != Step.INIT_1 && step != Step.INIT_2 -> return
            error != 0 -> found(Extension.UNSUPPORTED)
            step == Step.INIT_1 -> {
                step = Step.INIT_2
                writeRegister(0xA400FB, 0x00)
            }
            else -> {
                step = Step.READ_ID
                // The extension's 6-byte ID.
                send(byteArrayOf(READ_MEMORY, 0x04, 0xA4.toByte(), 0x00, 0xFA.toByte(), 0x00, 6))
            }
        }
    }

    private fun readData(r: ByteArray) {
        if (step != Step.READ_ID) return
        val error = r[3].u() and 0x0F
        if (error != 0 || r.size < 12) return found(Extension.UNSUPPORTED)
        found(identify(r.copyOfRange(6, 12)))
    }

    private fun found(e: Extension) {
        step = Step.IDLE
        extension = e
        reportingMode()
    }

    /** Buttons only, or buttons and 8 extension bytes; continuous, so that silence means the remote is gone. */
    private fun reportingMode() {
        val mode = if (extension == Extension.NUNCHUK || extension == Extension.CLASSIC) 0x32 else 0x30
        send(byteArrayOf(REPORTING_MODE, 0x04, mode.toByte()))
    }

    private fun writeRegister(address: Int, value: Int) {
        val r = ByteArray(22)
        r[0] = WRITE_MEMORY
        r[1] = 0x04 // control registers, not EEPROM
        r[2] = (address shr 16).toByte()
        r[3] = (address shr 8).toByte()
        r[4] = address.toByte()
        r[5] = 1
        r[6] = value.toByte()
        send(r)
    }

    private fun data(r: ByteArray) {
        val hi = r[1].u()
        val lo = r[2].u()
        val ext = extensionBytes(r)
        pad(
            when {
                extension == Extension.CLASSIC && ext != null && ext.size >= 6 -> classic(ext, lo and 0x80 != 0)
                extension == Extension.NUNCHUK && ext != null && ext.size >= 6 -> nunchuk(hi, lo, ext)
                else -> sideways(hi, lo)
            },
        )
    }

    companion object {
        // Output reports.
        private const val LEDS: Byte = 0x11
        private const val REPORTING_MODE: Byte = 0x12
        private const val STATUS_REQUEST: Byte = 0x15
        private const val WRITE_MEMORY: Byte = 0x16
        private const val READ_MEMORY: Byte = 0x17

        // Input reports.
        private const val STATUS = 0x20
        private const val READ_DATA = 0x21
        private const val ACK = 0x22

        // Core buttons, first byte.
        private const val LEFT = 0x01
        private const val RIGHT = 0x02
        private const val DOWN = 0x04
        private const val UP = 0x08
        private const val PLUS = 0x10
        // Second byte.
        private const val TWO = 0x01
        private const val ONE = 0x02
        private const val B = 0x04
        private const val A = 0x08
        private const val MINUS = 0x10
        private const val HOME = 0x80

        private const val STICK_MAX = 32767
        private const val TRIGGER_MAX = 255

        private fun Byte.u() = toInt() and 0xFF

        /** LED 1 to 4 for players 0 to 3, then two neighbouring LEDs for players 4 to 7. */
        private val PLAYER_LEDS = intArrayOf(0x1, 0x2, 0x4, 0x8, 0x3, 0x6, 0xC, 0x9)

        fun leds(player: Int): Byte = (PLAYER_LEDS[player.mod(PLAYER_LEDS.size)] shl 4).toByte()

        /** The extension with the 6-byte ID read from 0xA400FA. */
        fun identify(id: ByteArray): Extension {
            if (id.size != 6 || id[2].u() != 0xA4 || id[3].u() != 0x20) return Extension.UNSUPPORTED
            return when {
                id[4].u() == 0x00 && id[5].u() == 0x00 -> Extension.NUNCHUK
                // Classic Controller (00 00 ..) and Classic Controller Pro (01 00 ..).
                id[4].u() == 0x01 && id[5].u() == 0x01 -> Extension.CLASSIC
                else -> Extension.UNSUPPORTED
            }
        }

        /** The extension bytes of a data report, if it has any. */
        fun extensionBytes(r: ByteArray): ByteArray? {
            val offset = when (r[0].u()) {
                0x32, 0x34 -> 3
                0x35 -> 6
                0x36 -> 13
                0x37 -> 16
                else -> return null
            }
            return if (r.size > offset) r.copyOfRange(offset, r.size) else null
        }

        private fun key(code: Int, down: Boolean) = intArrayOf(GamepadBridge.EV_KEY, code, if (down) 1 else 0)
        private fun abs(code: Int, value: Int) = intArrayOf(GamepadBridge.EV_ABS, code, value)
        private fun on(bits: Int, mask: Int) = bits and mask != 0
        private fun dir(plus: Boolean, minus: Boolean) = (if (plus) 1 else 0) - (if (minus) 1 else 0)

        /** [v] around [center], [range] to either side, as -STICK_MAX..STICK_MAX (up is negative with [flip]). */
        private fun stick(v: Int, center: Int, range: Int, flip: Boolean = false): Int {
            val x = ((v - center).toFloat() / range).coerceIn(-1f, 1f) * STICK_MAX
            return (if (flip) -x else x).roundToInt()
        }

        private fun state(keys: Map<Int, Boolean>, axes: Map<Int, Int>): List<IntArray> {
            val all = ArrayList<IntArray>()
            for (code in GamepadBridge.PAD_KEYS) all += key(code, keys[code] == true)
            for (code in GamepadBridge.PAD_AXES) all += abs(code, axes[code] ?: 0)
            return all
        }

        /** A remote alone, held sideways: its D-pad steers, 2 and 1 are the right-hand buttons. */
        fun sideways(hi: Int, lo: Int): List<IntArray> = state(
            mapOf(
                GamepadBridge.BTN_SOUTH to on(lo, TWO),
                GamepadBridge.BTN_EAST to on(lo, ONE),
                GamepadBridge.BTN_NORTH to on(lo, A),
                GamepadBridge.BTN_TR to on(lo, B),
                GamepadBridge.BTN_START to on(hi, PLUS),
                GamepadBridge.BTN_SELECT to on(lo, MINUS),
                GamepadBridge.BTN_MODE to on(lo, HOME),
            ),
            // Held sideways, the remote's up points left.
            mapOf(
                GamepadBridge.ABS_HAT0X to dir(on(hi, DOWN), on(hi, UP)),
                GamepadBridge.ABS_HAT0Y to dir(on(hi, LEFT), on(hi, RIGHT)),
            ),
        )

        /** A remote held upright with a Nunchuk: its stick, C and Z join the remote's buttons. */
        fun nunchuk(hi: Int, lo: Int, ext: ByteArray): List<IntArray> {
            val b = ext[5].u()
            return state(
                mapOf(
                    GamepadBridge.BTN_SOUTH to on(lo, A),
                    GamepadBridge.BTN_TR to on(lo, B),
                    GamepadBridge.BTN_WEST to on(lo, ONE),
                    GamepadBridge.BTN_NORTH to on(lo, TWO),
                    GamepadBridge.BTN_START to on(hi, PLUS),
                    GamepadBridge.BTN_SELECT to on(lo, MINUS),
                    GamepadBridge.BTN_MODE to on(lo, HOME),
                    // Pressed is 0.
                    GamepadBridge.BTN_EAST to !on(b, 0x02), // C
                    GamepadBridge.BTN_TL to !on(b, 0x01), // Z
                ),
                mapOf(
                    GamepadBridge.ABS_X to stick(ext[0].u(), 128, 100),
                    GamepadBridge.ABS_Y to stick(ext[1].u(), 128, 100, flip = true),
                    GamepadBridge.ABS_HAT0X to dir(on(hi, RIGHT), on(hi, LEFT)),
                    GamepadBridge.ABS_HAT0Y to dir(on(hi, DOWN), on(hi, UP)),
                ),
            )
        }

        /** A Classic Controller (or Pro): buttons by position, as on an Xbox pad; the remote adds only Home. */
        fun classic(e: ByteArray, remoteHome: Boolean): List<IntArray> {
            val b4 = e[4].u().inv() // pressed is 0
            val b5 = e[5].u().inv()
            val lx = e[0].u() and 0x3F
            val ly = e[1].u() and 0x3F
            val rx = (e[0].u() and 0xC0 shr 3) or (e[1].u() and 0xC0 shr 5) or (e[2].u() and 0x80 shr 7)
            val ry = e[2].u() and 0x1F
            val lt = (e[2].u() and 0x60 shr 2) or (e[3].u() and 0xE0 shr 5)
            val rt = e[3].u() and 0x1F
            // The Pro's triggers only click: then the click is a full press.
            fun trigger(analog: Int, click: Boolean) = if (click) TRIGGER_MAX else analog * TRIGGER_MAX / 31
            return state(
                mapOf(
                    GamepadBridge.BTN_SOUTH to on(b5, 0x40), // b
                    GamepadBridge.BTN_EAST to on(b5, 0x10), // a
                    GamepadBridge.BTN_WEST to on(b5, 0x20), // y
                    GamepadBridge.BTN_NORTH to on(b5, 0x08), // x
                    GamepadBridge.BTN_TL to on(b5, 0x80), // ZL
                    GamepadBridge.BTN_TR to on(b5, 0x04), // ZR
                    GamepadBridge.BTN_START to on(b4, 0x04),
                    GamepadBridge.BTN_SELECT to on(b4, 0x10),
                    GamepadBridge.BTN_MODE to (on(b4, 0x08) || remoteHome),
                ),
                mapOf(
                    GamepadBridge.ABS_X to stick(lx, 32, 26),
                    GamepadBridge.ABS_Y to stick(ly, 32, 26, flip = true),
                    GamepadBridge.ABS_RX to stick(rx, 16, 13),
                    GamepadBridge.ABS_RY to stick(ry, 16, 13, flip = true),
                    GamepadBridge.ABS_Z to trigger(lt, on(b4, 0x20)),
                    GamepadBridge.ABS_RZ to trigger(rt, on(b4, 0x02)),
                    GamepadBridge.ABS_HAT0X to dir(on(b4, 0x80), on(b5, 0x02)),
                    GamepadBridge.ABS_HAT0Y to dir(on(b4, 0x40), on(b5, 0x01)),
                ),
            )
        }
    }
}
