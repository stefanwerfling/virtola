package app.virtola

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.hypot

/**
 * The phone's screen as a touchpad, while the desktop is only on connected
 * displays: one finger moves the pointer (relative, faster with faster
 * moves), a tap clicks, a two-finger tap right-clicks, two fingers scroll,
 * and tap-then-hold drags. [dark]: black and without a hint, a tap only
 * calls [onWake].
 */
@SuppressLint("ViewConstructor")
class Touchpad(
    context: Context,
    private val pointer: Pointer,
    private val onWake: () -> Unit,
) : View(context) {

    /** Where the gestures go: X pointer motion and buttons. */
    interface Pointer {
        fun move(dx: Int, dy: Int)
        fun button(button: Int, down: Boolean)
    }

    var dark = false
        set(value) {
            field = value
            invalidate()
        }

    /** Shown below the hint, e.g. where the desktop is. */
    var note: String = ""
        set(value) {
            field = value
            invalidate()
        }

    private val density = resources.displayMetrics.density
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(150, 255, 255, 255)
        textSize = 15 * resources.displayMetrics.scaledDensity
    }

    private var lastX = 0f
    private var lastY = 0f
    private var downX = 0f
    private var downY = 0f
    private var downAt = 0L
    private var lastTapAt = 0L
    private var moved = false
    private var twoFingers = false
    private var dragging = false
    /** Fractions of X pixels and scroll steps not sent yet. */
    private var restX = 0f
    private var restY = 0f
    private var scrollX = 0f
    private var scrollY = 0f

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(if (dark) Color.BLACK else Color.rgb(24, 25, 28))
        if (dark) return
        val hint = "Touchpad\n\nMove: one finger · Click: tap · Right click: tap with two fingers\n" +
            "Scroll: two fingers · Drag: tap, then hold and move" + if (note.isEmpty()) "" else "\n\n$note"
        val pad = (24 * density).toInt()
        val layout = StaticLayout.Builder.obtain(hint, 0, hint.length, text, width - 2 * pad)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .build()
        canvas.save()
        canvas.translate(pad.toFloat(), (height - layout.height) / 2f)
        layout.draw(canvas)
        canvas.restore()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val now = SystemClock.uptimeMillis()
        if (dark) {
            if (e.actionMasked == MotionEvent.ACTION_UP) onWake()
            return true
        }
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x
                downY = e.y
                lastX = e.x
                lastY = e.y
                downAt = now
                moved = false
                twoFingers = false
                restX = 0f
                restY = 0f
                // Tap, then down again: drag with the button held.
                if (now - lastTapAt < DOUBLE_TAP_MS) {
                    dragging = true
                    pointer.button(1, true)
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                twoFingers = true
                lastX = centerX(e)
                lastY = centerY(e)
                scrollX = 0f
                scrollY = 0f
            }
            MotionEvent.ACTION_MOVE -> {
                val x = if (twoFingers) centerX(e) else e.x
                val y = if (twoFingers) centerY(e) else e.y
                val dx = (x - lastX) / density
                val dy = (y - lastY) / density
                lastX = x
                lastY = y
                if (hypot(e.x - downX, e.y - downY) > SLOP_DP * density) moved = true
                if (twoFingers) scroll(dx, dy) else move(dx, dy)
            }
            MotionEvent.ACTION_POINTER_UP -> {
                // The finger left stays; it should not jump.
                val stays = if (e.actionIndex == 0) 1 else 0
                lastX = e.getX(stays)
                lastY = e.getY(stays)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val tap = e.actionMasked == MotionEvent.ACTION_UP && !moved && now - downAt < TAP_MS
                if (dragging) {
                    dragging = false
                    pointer.button(1, false)
                    lastTapAt = 0
                } else if (tap) {
                    val b = if (twoFingers) 3 else 1
                    pointer.button(b, true)
                    pointer.button(b, false)
                    lastTapAt = if (twoFingers) 0 else now
                }
            }
        }
        return true
    }

    /** dp of finger travel -> X pixels, with acceleration for fast moves. */
    private fun move(dx: Float, dy: Float) {
        val speed = BASE_SPEED + minOf(hypot(dx, dy) / ACCELERATION_DP, MAX_EXTRA_SPEED)
        restX += dx * speed
        restY += dy * speed
        val ix = restX.toInt()
        val iy = restY.toInt()
        if (ix == 0 && iy == 0) return
        restX -= ix
        restY -= iy
        pointer.move(ix, iy)
    }

    /** Fingers moving up scroll down, as on a touch screen. */
    private fun scroll(dx: Float, dy: Float) {
        scrollY += dy
        scrollX += dx
        while (abs(scrollY) >= SCROLL_STEP_DP) {
            val up = scrollY > 0
            click(if (up) 4 else 5)
            scrollY -= if (up) SCROLL_STEP_DP else -SCROLL_STEP_DP
        }
        while (abs(scrollX) >= SCROLL_STEP_DP) {
            val left = scrollX > 0
            click(if (left) 6 else 7)
            scrollX -= if (left) SCROLL_STEP_DP else -SCROLL_STEP_DP
        }
    }

    private fun click(button: Int) {
        pointer.button(button, true)
        pointer.button(button, false)
    }

    private fun centerX(e: MotionEvent) = (0 until e.pointerCount).map { e.getX(it) }.average().toFloat()
    private fun centerY(e: MotionEvent) = (0 until e.pointerCount).map { e.getY(it) }.average().toFloat()

    private companion object {
        const val TAP_MS = 250L
        const val DOUBLE_TAP_MS = 300L
        const val SLOP_DP = 8f
        /** X pixels per dp, slow; up to [MAX_EXTRA_SPEED] more for fast moves. */
        const val BASE_SPEED = 1.5f
        const val MAX_EXTRA_SPEED = 2.5f
        /** dp per move event at which the speed has grown by one. */
        const val ACCELERATION_DP = 8f
        const val SCROLL_STEP_DP = 24f
    }
}
