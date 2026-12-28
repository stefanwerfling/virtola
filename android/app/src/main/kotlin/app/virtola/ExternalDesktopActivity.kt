package app.virtola

import android.app.Activity
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PointerIcon
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager

/**
 * A machine's desktop on a display connected to the phone (HDMI, a USB-C
 * hub, Miracast): the part of the X screen the window manager gave that
 * display's output (see Monitors), full screen and unscaled where the
 * sizes allow. A mouse or keyboard used on that display controls the
 * machine; so does touch, on a touch monitor, as a mouse.
 *
 * Started by DesktopActivity on each connected display (it unlocks locked
 * machines first); ends when its display goes or the machine stops.
 */
class ExternalDesktopActivity : Activity(), SurfaceHolder.Callback {
    private lateinit var machineId: String
    private var output = 0
    private var monitors: Monitors? = null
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

    private val onScreen: (HardwareScreen) -> Unit = { s ->
        screen = s
        screenChanged = true
        markDirty()
    }

    private val onLayout: (Map<Int, Rect>) -> Unit = { layout ->
        val r = layout[output] ?: Rect()
        if (r != src) {
            src = Rect(r)
            runOnUiThread(::relayout)
        }
    }

    private val onDisplays: () -> Unit = {
        if (monitors?.external?.get(output)?.displayId != display?.displayId) finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        machineId = intent.getStringExtra(EXTRA_MACHINE) ?: return finish()
        output = intent.getIntExtra(EXTRA_OUTPUT, 0)
        val runner = Virtola.runner(this)
        val m = runner.monitors(machineId)
        // Only on the display this output stands for.
        if (m == null || m.external[output]?.displayId != display?.displayId) return finish()
        monitors = m
        shown["$machineId/$output"] = this
        xServer = runner.xServer(machineId)?.also { it.screenListeners += onScreen }
        screen = runner.screen(machineId)
        m.layoutListeners += onLayout
        m.displayListeners += onDisplays
        onLayout(m.layout)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        view = SurfaceView(this).apply {
            isFocusable = true
            isFocusableInTouchMode = true
            // The X server draws its own cursor.
            pointerIcon = PointerIcon.getSystemIcon(context, PointerIcon.TYPE_NULL)
            holder.addCallback(this@ExternalDesktopActivity)
            setOnTouchListener { _, e -> onPointer(e) }
            setOnGenericMotionListener { _, e -> onPointer(e) }
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> relayout() }
        }
        setContentView(view)
        view.requestFocus()
        window.insetsController?.apply {
            hide(WindowInsets.Type.systemBars())
            systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    override fun onResume() {
        super.onResume()
        if (!fullscreenAsked) {
            fullscreenAsked = true
            view.post(::requestFullscreen)
        }
    }

    private var fullscreenAsked = false

    /**
     * Connected displays may show apps in windows (a desktop of their own,
     * as on Samsung phones): this one fills its display.
     */
    private fun requestFullscreen() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        requestFullscreenMode(
            Activity.FULLSCREEN_MODE_REQUEST_ENTER,
            object : android.os.OutcomeReceiver<Void, Throwable> {
                override fun onResult(result: Void?) {
                    Log.i(TAG, "Full screen on display output $output")
                }
                override fun onError(error: Throwable) {
                    Log.i(TAG, "No full screen on display output $output: ${error.message}")
                }
            },
        )
    }

    override fun onDestroy() {
        shown.remove("$machineId/$output", this)
        xServer?.screenListeners?.remove(onScreen)
        monitors?.layoutListeners?.remove(onLayout)
        monitors?.displayListeners?.remove(onDisplays)
        running = false
        synchronized(lock) { lock.notifyAll() }
        renderThread?.join(SURFACE_RELEASE_MS)
        x?.close()
        x = null
        super.onDestroy()
    }

    // Drawn while visible: on the connected display, that is while it is on.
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

    /** The renderer still draws into the surface; guarded by [lock]. */
    private var surfaceInUse = false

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
        if (vw == 0 || vh == 0 || s.isEmpty) {
            dst = Rect()
        } else {
            val scale = minOf(vw.toFloat() / s.width(), vh.toFloat() / s.height())
            val w = (s.width() * scale).toInt()
            val h = (s.height() * scale).toInt()
            dst = Rect((vw - w) / 2, (vh - h) / 2, (vw - w) / 2 + w, (vh - h) / 2 + h)
        }
        markDirty()
    }

    private fun connect(): X11Client? {
        val runner = Virtola.runner(this)
        val session = runner.session(machineId) ?: return null
        val socket = runner.xSocket(machineId, session)
        return runCatching {
            X11Client.connect(socket.path).apply {
                onDamage = { left, top, w, h ->
                    if (Rect.intersects(src, Rect(left, top, left + w, top + h))) markDirty()
                }
                onClosed = { runOnUiThread { finish() } }
                startEvents()
            }
        }.onFailure { Log.w(TAG, "X not ready", it) }.getOrNull()
    }

    private fun render() {
        var gl: DesktopGl? = null
        var last = 0L
        val runner = Virtola.runner(this)
        try {
            while (running) {
                if (!runner.isRunning(machineId)) {
                    runOnUiThread { finish() }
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
        if (e.keyCode in DesktopActivity.VOLUME_KEYS) return super.dispatchKeyEvent(e)
        val client = x ?: return true
        keys.forward(client, e)
        return true
    }

    private fun releaseInput() {
        val client = x ?: return
        Thread {
            keys.release(client)
            for ((mask, b) in DesktopActivity.BUTTONS) if (buttons and mask != 0) client.button(b, false)
            buttons = 0
        }.start()
    }

    companion object {
        private const val TAG = "VirtolaExternal"
        private const val EXTRA_MACHINE = "machine"
        private const val EXTRA_OUTPUT = "output"
        private const val FRAME_MS = 16L
        private const val SURFACE_RELEASE_MS = 1000L

        /**
         * Asks for a full screen window, where the display would give a
         * floating one. Not public API (ActivityOptions.setLaunchWindowingMode,
         * WINDOWING_MODE_FULLSCREEN): where Android refuses, the window has
         * a full screen button of its own.
         */
        private fun fullscreenWindowing(options: ActivityOptions) {
            runCatching {
                ActivityOptions::class.java.getMethod("setLaunchWindowingMode", Int::class.javaPrimitiveType)
                    .invoke(options, 1)
            }.onFailure { Log.i(TAG, "No full screen windowing mode: $it") }
        }

        /** "<machine>/<output>" -> the activity showing it. */
        private val shown = java.util.concurrent.ConcurrentHashMap<String, ExternalDesktopActivity>()

        /**
         * Shows machine [id]'s desktop on each connected display that does not
         * show it yet. Only from a visible activity: Android does not let
         * apps in the background open windows.
         */
        fun showAll(context: Context, id: String) {
            val monitors = Virtola.runner(context).monitors(id) ?: return
            for ((output, display) in monitors.external) {
                if (shown["$id/$output"]?.display?.displayId == display.displayId) continue
                val intent = Intent(context, ExternalDesktopActivity::class.java)
                    .putExtra(EXTRA_MACHINE, id)
                    .putExtra(EXTRA_OUTPUT, output)
                    // A task of its own on each display.
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
                val size = display.mode.let { Rect(0, 0, it.physicalWidth, it.physicalHeight) }
                val options = ActivityOptions.makeBasic().setLaunchDisplayId(display.displayId)
                    .setLaunchBounds(size)
                fullscreenWindowing(options)
                runCatching { context.startActivity(intent, options.toBundle()) }
                    .onFailure { Log.w(TAG, "Cannot open the desktop on display ${display.displayId}", it) }
            }
        }
    }
}
