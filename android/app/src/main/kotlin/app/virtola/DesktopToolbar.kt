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
 */
@SuppressLint("ViewConstructor")
class DesktopToolbar(
    context: Context,
    private val actions: List<Action>,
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

    private fun placeButton() {
        val freeW = (width - button.width).coerceAtLeast(0)
        val freeH = (height - button.height).coerceAtLeast(0)
        button.x = fx * freeW
        button.y = fy * freeH
        if (isMenuOpen) placePanel()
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
                        val freeH = (height - button.height).coerceAtLeast(1)
                        fx = ((startX + dx) / freeW).coerceIn(0f, 1f)
                        fy = ((startY + dy) / freeH).coerceIn(0f, 1f)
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
