package app.virtola

import android.app.Presentation
import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PointerIcon
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import java.io.Closeable

/**
 * A machine's desktop on a display connected to the phone (HDMI, a USB-C
 * hub, Miracast): the part of the X screen the window manager gave that
 * display's output (see Monitors), drawn straight from the screen's
 * hardware buffer. A Presentation, Android's window for second screens:
 * it fills the display, above what the phone would show there (on Samsung
 * phones DeX), so the display shows Cinnamon and nothing else. A mouse or
 * keyboard used on that display controls the machine; so does touch, on a
 * touch monitor, as a mouse.
 *
 * ExternalScreens opens and closes them.
 */
class ExternalScreen(
    context: Context,
    display: Display,
    private val machineId: String,
    private val output: Int,
    private val monitors: Monitors,
) : Presentation(context, display), SurfaceHolder.Callback {
    private val runner = Virtola.runner(context)
    private val main = Handler(Looper.getMainLooper())
    private var xServer: XServer? = null

    @Volatile private var screen: HardwareScreen? = null
    @Volatile private var screenChanged = false
    @Volatile private var holder: SurfaceHolder? = null
    @Volatile private var running = false
    @Volatile private var dirty = true
    @Volatile private var x: X11Client? = null
    /** This display's part of the X screen; empty while it has none. */
    @Volatile private var src = Rect()
    /** Where [src] is drawn in the view. */
    @Volatile private var dst = Rect()
    private val lock = Object()
    private var renderThread: Thread? = null
    private lateinit var view: SurfaceView
    private val keys = KeyForwarder()
    private var buttons = 0
    /** The renderer still draws into the surface; guarded by [lock]. */
    private var surfaceInUse = false

    private val onScreen: (HardwareScreen) -> Unit = { s ->
        screen = s
        screenChanged = true
        markDirty()
    }

    private val onLayout: (Map<Int, Rect>) -> Unit = { layout ->
        val r = layout[output] ?: Rect()
        if (r != src) {
            src = Rect(r)
            main.post(::relayout)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        xServer = runner.xServer(machineId)?.also { it.screenListeners += onScreen }
        screen = runner.screen(machineId)
        monitors.layoutListeners += onLayout
        onLayout(monitors.layout)

        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        view = SurfaceView(context).apply {
            isFocusable = true
            isFocusableInTouchMode = true
            // The X server draws its own cursor.
            pointerIcon = PointerIcon.getSystemIcon(context, PointerIcon.TYPE_NULL)
            holder.addCallback(this@ExternalScreen)
            setOnTouchListener { _, e -> onPointer(e) }
            setOnGenericMotionListener { _, e -> onPointer(e) }
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> relayout() }
        }
        setContentView(view)
        view.requestFocus()
        window?.insetsController?.apply {
            hide(WindowInsets.Type.systemBars())
            systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    override fun onStart() {
        super.onStart()
        running = true
        dirty = true
        val previous = renderThread
        renderThread = Thread {
            previous?.join()
            render()
        }.apply { name = "external-render-$output"; start() }
    }

    override fun onStop() {
        running = false
        synchronized(lock) { lock.notifyAll() }
        releaseInput()
        xServer?.screenListeners?.remove(onScreen)
        monitors.layoutListeners.remove(onLayout)
        renderThread?.join(SURFACE_RELEASE_MS)
        x?.close()
        x = null
        super.onStop()
    }

    override fun surfaceCreated(h: SurfaceHolder) {
        holder = h
        markDirty()
    }

    override fun surfaceChanged(h: SurfaceHolder, format: Int, width: Int, height: Int) {
        holder = h
        relayout()
    }

    override fun surfaceDestroyed(h: SurfaceHolder) {
        synchronized(lock) {
            holder = null
            lock.notifyAll()
            val until = SystemClock.uptimeMillis() + SURFACE_RELEASE_MS
            while (surfaceInUse && SystemClock.uptimeMillis() < until) lock.wait(50)
        }
    }

    private fun markDirty() {
        dirty = true
        synchronized(lock) { lock.notifyAll() }
    }

    /** [src] as large as fits the view, centered: 1:1 when the sizes match. */
    private fun relayout() {
        if (!::view.isInitialized) return
        val vw = view.width
        val vh = view.height
        val s = src
        dst = if (vw == 0 || vh == 0 || s.isEmpty) {
            Rect()
        } else {
            val scale = minOf(vw.toFloat() / s.width(), vh.toFloat() / s.height())
            val w = (s.width() * scale).toInt()
            val h = (s.height() * scale).toInt()
            Rect((vw - w) / 2, (vh - h) / 2, (vw - w) / 2 + w, (vh - h) / 2 + h)
        }
        markDirty()
    }

    private fun connect(): X11Client? {
        val session = runner.session(machineId) ?: return null
        val socket = runner.xSocket(machineId, session)
        return runCatching {
            X11Client.connect(socket.path).apply {
                onDamage = { left, top, w, h ->
                    if (Rect.intersects(src, Rect(left, top, left + w, top + h))) markDirty()
                }
                onClosed = { main.post(::dismiss) }
                startEvents()
            }
        }.onFailure { Log.w(TAG, "X not ready", it) }.getOrNull()
    }

    private fun render() {
        var gl: DesktopGl? = null
        var last = 0L
        try {
            while (running) {
                if (!runner.isRunning(machineId)) {
                    main.post(::dismiss)
                    break
                }
                if (x == null) x = connect()
                val client = x
                if (client == null) {
                    Thread.sleep(250)
                    continue
                }
                synchronized(lock) {
                    if (running && (holder == null || !dirty) && !(holder == null && surfaceInUse)) {
                        lock.wait(1000)
                    }
                }
                if (!running) break
                val h = holder
                if (h == null) {
                    gl?.detach()
                    synchronized(lock) { surfaceInUse = false; lock.notifyAll() }
                    continue
                }
                if (!dirty) continue
                if (screenChanged) {
                    screenChanged = false
                    gl?.close()
                    gl = null
                    synchronized(lock) { surfaceInUse = false; lock.notifyAll() }
                }
                val s = screen ?: break
                val wait = FRAME_MS - (SystemClock.uptimeMillis() - last)
                if (wait > 0) Thread.sleep(wait)
                last = SystemClock.uptimeMillis()
                dirty = false
                client.damageSubtract()
                if (holder !== h) {
                    dirty = true
                    continue
                }
                if (gl == null) gl = DesktopGl(s.width, s.height, s)
                if (!gl.hasSurface) {
                    val attached = synchronized(lock) {
                        holder === h && runCatching { gl.attach(h.surface) }
                            .onFailure { Log.w(TAG, "Cannot draw into the surface", it) }
                            .isSuccess
                            .also { surfaceInUse = it }
                    }
                    if (!attached) {
                        Thread.sleep(100)
                        continue
                    }
                }
                val part = src
                gl.draw(if (part.isEmpty) Rect() else dst, part)
                if (!gl.swap()) gl.detach()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Drawing on display output $output failed", e)
        } finally {
            gl?.close()
            synchronized(lock) { surfaceInUse = false; lock.notifyAll() }
        }
    }

    // --- Input ---------------------------------------------------------------

    private fun onPointer(e: MotionEvent): Boolean {
        val client = x ?: return true
        val r = dst
        val s = src
        if (r.isEmpty || s.isEmpty) return true
        val px = s.left + ((e.x - r.left) * s.width() / r.width()).toInt().coerceIn(0, s.width() - 1)
        val py = s.top + ((e.y - r.top) * s.height() / r.height()).toInt().coerceIn(0, s.height() - 1)
        if (e.actionMasked == MotionEvent.ACTION_SCROLL) {
            client.motion(px, py)
            val v = e.getAxisValue(MotionEvent.AXIS_VSCROLL)
            val hs = e.getAxisValue(MotionEvent.AXIS_HSCROLL)
            if (v != 0f) click(client, if (v > 0) 4 else 5)
            if (hs != 0f) click(client, if (hs > 0) 7 else 6)
            return true
        }
        client.motion(px, py)
        // A touch monitor: touching is the left button.
        val state = if (e.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER) {
            if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) 0
            else MotionEvent.BUTTON_PRIMARY
        } else {
            e.buttonState
        }
        for ((mask, xButton) in DesktopActivity.BUTTONS) {
            val was = buttons and mask != 0
            val now = state and mask != 0
            if (was != now) client.button(xButton, now)
        }
        buttons = state
        return true
    }

    private fun click(client: X11Client, button: Int) {
        client.button(button, true)
        client.button(button, false)
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        // A mouse right click arrives as BACK; it is handled as a button.
        if (e.keyCode == KeyEvent.KEYCODE_BACK && e.isFromSource(InputDevice.SOURCE_MOUSE)) return true
        // Back does not close the desktop here; it is a key of the machine's.
        if (e.keyCode in DesktopActivity.VOLUME_KEYS) return super.dispatchKeyEvent(e)
        if (GamepadBridge.key(e)) return true
        val client = x ?: return true
        keys.forward(client, e)
        return true
    }

    override fun dispatchGenericMotionEvent(e: MotionEvent): Boolean {
        if (GamepadBridge.motion(e)) return true
        return super.dispatchGenericMotionEvent(e)
    }

    /** On the UI thread, in order with the input events and before the connection closes. */
    private fun releaseInput() {
        val client = x ?: return
        // A connection already gone has nothing held.
        runCatching {
            keys.release(client)
            for ((mask, b) in DesktopActivity.BUTTONS) if (buttons and mask != 0) client.button(b, false)
        }
        buttons = 0
    }

    private companion object {
        const val TAG = "VirtolaExternal"
        const val FRAME_MS = 16L
        const val SURFACE_RELEASE_MS = 1000L
    }
}

/**
 * The ExternalScreens of a running machine: one on each connected display,
 * from when the machine is [shown] (right away, or once a locked machine
 * was unlocked) until it stops. On the main thread.
 */
class ExternalScreens(
    context: Context,
    private val id: String,
    private val monitors: Monitors,
    /** A locked machine shows nothing before it is unlocked. */
    locked: Boolean,
) : Closeable {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val displays = app.getSystemService(android.hardware.display.DisplayManager::class.java)
    private val open = HashMap<Int, ExternalScreen>()
    /** Android display id -> failed tries to show on it; forgotten when it goes. */
    private val failures = HashMap<Int, Int>()
    private val retry = Runnable { update() }
    /** Displays [onRefused] was called for. */
    private val refusedOnce = HashSet<Int>()

    /**
     * Called once per display when Android refuses the desktop's window on
     * it: newer versions (17 on the S23) take a presentation only while the
     * app has the top focus, which DeX takes when it starts on a new
     * display. Set by what can take it back. On the main thread.
     */
    var onRefused: (() -> Unit)? = null
    private var allowed = !locked
    private var closed = false

    private val onDisplays: () -> Unit = { update() }

    init {
        main.post {
            monitors.displayListeners += onDisplays
            update()
        }
    }

    /** The machine was unlocked: its desktop may show on the displays. */
    fun unlocked() = main.post {
        allowed = true
        // Shown again on the phone: displays given up on get new tries.
        failures.clear()
        update()
    }

    private fun update() {
        if (closed) return
        val wanted = if (allowed) monitors.external else emptyMap()
        open.entries.removeAll { (output, screen) ->
            val gone = wanted[output]?.displayId != screen.display.displayId
            if (gone) runCatching { screen.dismiss() }
            gone
        }
        failures.keys.retainAll(wanted.values.map { it.displayId }.toSet())
        refusedOnce.retainAll(wanted.values.map { it.displayId }.toSet())
        var again = Long.MAX_VALUE
        for ((output, display) in wanted) {
            if (output in open) continue
            val tries = failures[display.displayId] ?: 0
            if (tries >= MAX_TRIES) continue
            var made: ExternalScreen? = null
            val screen = runCatching {
                // Asked again each try: the window manager may know the display
                // only later. Presentation makes the window context of its own
                // (a window without an activity).
                val current = displays.getDisplay(display.displayId) ?: throw IllegalStateException("display gone")
                ExternalScreen(app, current, id, output, monitors).also {
                    made = it
                    // Android closes it when its display goes.
                    it.setOnDismissListener { _ -> if (open[output] === it) open.remove(output) }
                    it.show()
                }
            }.onFailure {
                Log.w(TAG, "$id: cannot show on display ${display.displayId} (try ${tries + 1})", it)
                made?.let { m -> runCatching { m.dismiss() } }
                if (it is WindowManager.InvalidDisplayException && refusedOnce.add(display.displayId)) onRefused?.invoke()
            }.getOrNull()
            if (screen != null) {
                open[output] = screen
                if (tries > 0) Log.i(TAG, "$id: showing on display ${display.displayId} (try ${tries + 1})")
                failures.remove(display.displayId)
            } else {
                // A dock or Miracast may announce a display before it takes
                // windows: tried again a little later each time.
                failures[display.displayId] = tries + 1
                if (tries + 1 < MAX_TRIES) again = minOf(again, FIRST_RETRY_MS shl tries)
            }
        }
        main.removeCallbacks(retry)
        if (again != Long.MAX_VALUE) main.postDelayed(retry, again)
    }

    override fun close() {
        main.post {
            closed = true
            main.removeCallbacks(retry)
            monitors.displayListeners -= onDisplays
            open.values.forEach { runCatching { it.dismiss() } }
            open.clear()
        }
    }

    private companion object {
        const val TAG = "VirtolaExternal"
        /**
         * Tries to show on a display: again after 0.5, 1, 2, 4, 8 and 16 s.
         * A simulated display on the S23 took windows only at the fifth.
         */
        const val MAX_TRIES = 7
        const val FIRST_RETRY_MS = 500L
    }
}
