package app.virtola

import android.view.KeyEvent

/**
 * Hands a hardware keyboard's keys to X: modifiers and special keys as
 * keys, printable keys as the character Android made of them for the
 * user's layout. Keeps track of what is held down, for [release].
 *
 * Only on the UI thread, where key events arrive: what is held is the
 * order of the calls, so they must not overtake each other.
 */
class KeyForwarder {
    /** Android keycodes currently held down -> X keycode sent for them. */
    private val heldKeys = HashMap<Int, Int>()
    private var xShift = false

    fun forward(client: X11Client, e: KeyEvent) {
        val down = e.action == KeyEvent.ACTION_DOWN
        if (e.action == KeyEvent.ACTION_MULTIPLE) return

        // Modifiers and special keys go through as keys.
        val special = Keysyms.special(e.keyCode)
        if (special != null) {
            if (special == 0) return // deliberately ignored (AltGr, Caps Lock)
            val (code, _) = client.keycodeFor(special) ?: return
            if (down) {
                if (e.keyCode !in Keysyms.MODIFIERS) syncShift(client, e.isShiftPressed)
                heldKeys[e.keyCode] = code
                client.key(code, true)
                if (special == Keysyms.SHIFT_L || special == Keysyms.SHIFT_R) xShift = true
            } else {
                heldKeys.remove(e.keyCode)
                client.key(code, false)
                if (special == Keysyms.SHIFT_L || special == Keysyms.SHIFT_R) xShift = false
            }
            return
        }

        // Printable: send the character Android produced for the user's
        // layout; Shift is set to whatever the X keymap needs for it.
        if (!down) return
        val meta = e.metaState and (KeyEvent.META_CTRL_MASK or KeyEvent.META_ALT_LEFT_ON or
            KeyEvent.META_META_MASK).inv()
        val unicode = e.getUnicodeChar(meta)
        if (unicode == 0 || unicode and COMBINING != 0) return
        val (code, needShift) = client.keycodeFor(Keysyms.fromUnicode(unicode)) ?: return
        syncShift(client, needShift)
        client.key(code, true)
        client.key(code, false)
        syncShift(client, e.isShiftPressed)
    }

    /** Presses or releases Shift in X so that it is [wanted]. */
    fun syncShift(client: X11Client, wanted: Boolean) {
        if (xShift == wanted) return
        val (code, _) = client.keycodeFor(Keysyms.SHIFT_L) ?: return
        client.key(code, wanted)
        xShift = wanted
    }

    /** Lets go of every key still held down in X. */
    fun release(client: X11Client) {
        val held = heldKeys.values.toList()
        val shift = xShift
        // Forgotten even if X cannot be told: a new connection starts with none held.
        heldKeys.clear()
        xShift = false
        held.forEach { client.key(it, false) }
        if (shift) client.keycodeFor(Keysyms.SHIFT_L)?.let { (code, _) -> client.key(code, false) }
    }

    private companion object {
        const val COMBINING = 0x80000000.toInt()
    }
}
