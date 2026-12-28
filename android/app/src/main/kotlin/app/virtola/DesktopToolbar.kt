package app.virtola

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import kotlin.math.hypot

/**
 * A small floating button over the desktop; tapping it opens a row of
 * actions, dragging moves it out of the way. Its place is remembered.
 * Arrows above and below it scroll what is under the pointer, a step per
 * tap, on and on while held.
 */
@SuppressLint("ViewConstructor")
class DesktopToolbar(
    context: Context,
    private val actions: List<Action>,
    /** One scroll wheel step, down or up. */
    private val scroll: (down: Boolean) -> Unit,
) : FrameLayout(context) {

    class Action(
        val icon: Int,
        val description: String,
        /** Whether the action is a switch that is currently on. */
        val isOn: () -> Boolean = { false },
        /** Whether the action is offered right now. */
        val isShown: () -> Boolean = { true },
        val run: () -> Unit,
    )

    private val prefs = context.getSharedPreferences("desktop", Context.MODE_PRIVATE)
    private val button = ImageView(context)
    private val scrollUp = ImageView(context)
    private val scrollDown = ImageView(context)
    private val panel = LinearLayout(context)
    private val actionViews = mutableListOf<Pair<Action, ImageView>>()

    /** Where the button sits, as a fraction of the free space (remembered). */
    private var fx = prefs.getFloat("toolbarX", 1f)
    private var fy = prefs.getFloat("toolbarY", 0.35f)

    init {
        button.apply {
            setImageResource(R.drawable.ic_desktop_menu)
            contentDescription = "Desktop tools"
            background = circle(Color.argb(150, 32, 33, 36))
            setPadding(dp(10), dp(10), dp(10), dp(10))
            alpha = IDLE_ALPHA
        }
        addView(button, LayoutParams(dp(BUTTON_DP), dp(BUTTON_DP)))
        for ((arrow, down) in listOf(scrollUp to false, scrollDown to true)) {
            arrow.apply {
                setImageResource(if (down) R.drawable.ic_desktop_scroll_down else R.drawable.ic_desktop_scroll_up)
                contentDescription = if (down) "Scroll down" else "Scroll up"
                background = GradientDrawable().apply {
                    cornerRadius = dp(ARROW_DP / 2).toFloat()
                    setColor(Color.argb(150, 32, 33, 36))
                }
                setPadding(dp(6), dp(4), dp(6), dp(4))
                alpha = IDLE_ALPHA
            }
            setupRepeating(arrow, down)
            addView(arrow, LayoutParams(dp(BUTTON_DP), dp(ARROW_DP)))
        }

        panel.apply {
            orientation = LinearLayout.HORIZONTAL
            background = GradientDrawable().apply {
                cornerRadius = dp(26).toFloat()
                setColor(Color.argb(225, 32, 33, 36))
            }
            setPadding(dp(4), dp(4), dp(4), dp(4))
            visibility = View.GONE
        }
        for (action in actions) {
            val view = ImageView(context).apply {
                setImageResource(action.icon)
                contentDescription = action.description
                tooltipText = action.description
                setPadding(dp(10), dp(10), dp(10), dp(10))
                setOnClickListener {
                    action.run()
                    closeMenu()
                }
            }
            actionViews += action to view
            panel.addView(view, LinearLayout.LayoutParams(dp(44), dp(44)))
        }
        addView(panel, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        setupDragging()
    }

    val isMenuOpen get() = panel.visibility == View.VISIBLE

    fun closeMenu() {
        panel.visibility = View.GONE
        button.alpha = IDLE_ALPHA
    }

    private fun openMenu() {
        for ((action, view) in actionViews) {
            view.background = if (action.isOn()) circle(Color.rgb(74, 128, 92)) else null
            view.visibility = if (action.isShown()) View.VISIBLE else View.GONE
        }
        panel.visibility = View.VISIBLE
        button.alpha = 1f
        placePanel()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        placeButton()
    }

    /** Only the button and the open menu take touches; the rest goes to the desktop. */
    override fun onInterceptTouchEvent(ev: MotionEvent) = false

    /** The arrows take room above and below the button. */
    private val arrowRoom get() = scrollUp.height + dp(ARROW_GAP_DP)

    private fun placeButton() {
        val freeW = (width - button.width).coerceAtLeast(0)
        val freeH = (height - button.height - 2 * arrowRoom).coerceAtLeast(0)
        button.x = fx * freeW
        button.y = arrowRoom + fy * freeH
        scrollUp.x = button.x
        scrollUp.y = button.y - arrowRoom
        scrollDown.x = button.x
        scrollDown.y = button.y + button.height + dp(ARROW_GAP_DP)
        if (isMenuOpen) placePanel()
    }

    /** A step on touching [arrow], then more while it is held. */
    @SuppressLint("ClickableViewAccessibility")
    private fun setupRepeating(arrow: ImageView, down: Boolean) {
        val again = object : Runnable {
            override fun run() {
                scroll(down)
                arrow.postDelayed(this, REPEAT_MS)
            }
        }
        arrow.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    arrow.alpha = 1f
                    scroll(down)
                    arrow.postDelayed(again, REPEAT_AFTER_MS)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    arrow.removeCallbacks(again)
                    arrow.alpha = IDLE_ALPHA
                }
            }
            true
        }
    }

    /** Next to the button, on the side with more room. */
    private fun placePanel() {
        panel.measure(
            MeasureSpec.makeMeasureSpec(width, MeasureSpec.AT_MOST),
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.AT_MOST),
        )
        val pw = panel.measuredWidth
        val ph = panel.measuredHeight
        val gap = dp(6)
        val left = button.x + button.width / 2 > width / 2
        panel.x = (if (left) button.x - pw - gap else button.x + button.width + gap)
            .coerceIn(0f, (width - pw).coerceAtLeast(0).toFloat())
        panel.y = (button.y + (button.height - ph) / 2).coerceIn(0f, (height - ph).coerceAtLeast(0).toFloat())
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupDragging() {
        val slop = ViewConfiguration.get(context).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        var startX = 0f
        var startY = 0f
        var dragging = false
        button.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX
                    downY = e.rawY
                    startX = button.x
                    startY = button.y
                    dragging = false
                    button.alpha = 1f
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (!dragging && hypot(dx, dy) > slop) {
                        dragging = true
                        closeMenu()
                        button.alpha = 1f
                    }
                    if (dragging) {
                        val freeW = (width - button.width).coerceAtLeast(1)
                        val freeH = (height - button.height - 2 * arrowRoom).coerceAtLeast(1)
                        fx = ((startX + dx) / freeW).coerceIn(0f, 1f)
                        fy = ((startY + dy - arrowRoom) / freeH).coerceIn(0f, 1f)
                        placeButton()
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        // Snap to the nearer side edge, like a chat head.
                        fx = if (fx < 0.5f) 0f else 1f
                        placeButton()
                        prefs.edit().putFloat("toolbarX", fx).putFloat("toolbarY", fy).apply()
                        button.alpha = IDLE_ALPHA
                    } else if (e.actionMasked == MotionEvent.ACTION_UP) {
                        if (isMenuOpen) closeMenu() else openMenu()
                    }
                }
            }
            true
        }
    }

    private fun circle(color: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    companion object {
        private const val BUTTON_DP = 44
        private const val ARROW_DP = 32
        private const val ARROW_GAP_DP = 4
        /** Holding an arrow: the first repeat, then one step each. */
        private const val REPEAT_AFTER_MS = 400L
        private const val REPEAT_MS = 70L
        private const val IDLE_ALPHA = 0.55f
    }
}

/** Lays [view] out to fill its parent, for the layers of the desktop screen. */
fun matchParent() = FrameLayout.LayoutParams(
    FrameLayout.LayoutParams.MATCH_PARENT,
    FrameLayout.LayoutParams.MATCH_PARENT,
)

/** Bottom-aligned, full width. */
fun bottomBar() = FrameLayout.LayoutParams(
    FrameLayout.LayoutParams.MATCH_PARENT,
    FrameLayout.LayoutParams.WRAP_CONTENT,
    Gravity.BOTTOM,
)
