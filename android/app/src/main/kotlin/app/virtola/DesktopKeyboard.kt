package app.virtola

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.SurfaceView
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView

/** Where text typed on the on-screen keyboard goes (the X server). */
interface TypingTarget {
    fun type(text: String)
    fun backspace(count: Int)
    fun forwardDelete(count: Int)
    fun enter()
    fun key(event: KeyEvent)
}

/**
 * The desktop's surface. It accepts the on-screen keyboard: the keyboard sees
 * a password-like field (no suggestions, no auto-correct) and every change is
 * passed on as key presses.
 */
class DesktopSurface(context: Context) : SurfaceView(context) {
    var typingTarget: TypingTarget? = null

    override fun onCheckIsTextEditor() = typingTarget != null

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val target = typingTarget ?: return null
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            EditorInfo.IME_FLAG_NO_FULLSCREEN or
            EditorInfo.IME_ACTION_NONE
        return TypingConnection(this, target)
    }
}

/**
 * Turns what the keyboard edits into key presses. Keyboards may "compose" a
 * word before committing it; the difference to the previous composing text is
 * typed (or erased) right away, so the desktop always shows what the user sees.
 */
private class TypingConnection(view: View, private val target: TypingTarget) :
    BaseInputConnection(view, false) {

    private var composing = ""

    private fun replaceComposing(text: String) {
        val common = composing.commonPrefixWith(text).length
        if (composing.length > common) target.backspace(composing.codePointCount(common, composing.length))
        if (text.length > common) target.type(text.substring(common))
        composing = text
    }

    override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
        replaceComposing(text.toString())
        composing = ""
        return true
    }

    override fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean {
        replaceComposing(text.toString())
        return true
    }

    override fun finishComposingText(): Boolean {
        composing = ""
        return true
    }

    override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
        if (beforeLength > 0) target.backspace(beforeLength)
        if (afterLength > 0) target.forwardDelete(afterLength)
        return true
    }

    override fun performEditorAction(actionCode: Int): Boolean {
        target.enter()
        return true
    }

    override fun sendKeyEvent(event: KeyEvent): Boolean {
        target.key(event)
        return true
    }
}

/**
 * A row of keys phone keyboards lack (Esc, Tab, Ctrl, arrows, ...), shown
 * above the on-screen keyboard. Ctrl, Alt and Super stay pressed for the next
 * key, so Ctrl+C is "Ctrl", then "c".
 */
class ExtraKeysBar(
    context: Context,
    private val onKey: (keysym: Int) -> Unit,
) : HorizontalScrollView(context) {

    /** Sticky modifiers (keysyms) the next key is pressed with. */
    val modifiers = linkedSetOf<Int>()
    private val modifierViews = mutableMapOf<Int, TextView>()

    init {
        isHorizontalScrollBarEnabled = false
        setBackgroundColor(Color.argb(235, 32, 33, 36))
        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        for ((label, keysym) in KEYS) {
            val modifier = keysym in MODIFIER_KEYS
            row.addView(
                TextView(context).apply {
                    text = label
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    gravity = Gravity.CENTER
                    minWidth = dp(48)
                    setPadding(dp(10), 0, dp(10), 0)
                    background = keyBackground(false)
                    isHapticFeedbackEnabled = true
                    setOnClickListener {
                        performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
                        if (modifier) toggle(keysym) else onKey(keysym)
                    }
                    if (modifier) modifierViews[keysym] = this
                },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(44)).apply {
                    setMargins(dp(2), dp(3), dp(2), dp(3))
                },
            )
        }
        addView(row)
    }

    private fun toggle(keysym: Int) {
        if (!modifiers.remove(keysym)) modifiers += keysym
        refresh()
    }

    /** Releases the sticky modifiers after they were used once. */
    fun clearModifiers() {
        if (modifiers.isEmpty()) return
        modifiers.clear()
        refresh()
    }

    private fun refresh() {
        modifierViews.forEach { (keysym, view) -> view.background = keyBackground(keysym in modifiers) }
    }

    private fun keyBackground(active: Boolean) = GradientDrawable().apply {
        cornerRadius = dp(6).toFloat()
        setColor(if (active) Color.rgb(74, 128, 92) else Color.rgb(60, 62, 66))
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    companion object {
        const val CTRL = 0xffe3
        const val ALT = 0xffe9
        const val SUPER = 0xffeb
        private val MODIFIER_KEYS = setOf(CTRL, ALT, SUPER)

        private val KEYS = listOf(
            "Esc" to 0xff1b,
            "Tab" to 0xff09,
            "Ctrl" to CTRL,
            "Alt" to ALT,
            "Super" to SUPER,
            "←" to 0xff51,
            "↑" to 0xff52,
            "↓" to 0xff54,
            "→" to 0xff53,
            "Home" to 0xff50,
            "End" to 0xff57,
            "PgUp" to 0xff55,
            "PgDn" to 0xff56,
            "Del" to 0xffff,
        ) + (1..12).map { "F$it" to 0xffbe + it - 1 }
    }
}
