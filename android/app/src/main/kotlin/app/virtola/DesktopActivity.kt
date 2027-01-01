package app.virtola

import android.Manifest
import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.view.PointerIcon
import android.graphics.Rect
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.HapticFeedbackConstants
import android.view.ViewConfiguration
import kotlin.math.hypot
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Toast
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * Shows a running machine's X display. The picture comes straight from the
 * Xvfb framebuffer file (shared memory, no encoding); input goes to the X
 * server through [X11Client] (XTEST).
 */
class DesktopActivity : Activity(), SurfaceHolder.Callback {

    private lateinit var surface: DesktopSurface
    private lateinit var toolbar: DesktopToolbar
    private lateinit var extraKeys: ExtraKeysBar
    private lateinit var machineId: String
    private lateinit var session: MachineRunner.Session
    private lateinit var socketFile: File
    private lateinit var fbFile: File
    /** The screen in a hardware buffer, if the X server runs outside the machine. */
    @Volatile private var screen: HardwareScreen? = null
    /** A new [screen] came (the desktop grew or shrank): drawing starts over. */
    @Volatile private var screenChanged = false
    private var xServer: XServer? = null
    private val onScreen: (HardwareScreen) -> Unit = { s ->
        screen = s
        screenChanged = true
        markDirty()
    }

    /** The desktop's monitors, if it can have several. */
    private var monitors: Monitors? = null
    /** The phone's part of the X screen (output 0); the whole screen with one monitor. */
    @Volatile private var src = Rect()
    /** Displays came or went: the desktop goes onto new ones (on the UI thread). */
    private val onDisplays: () -> Unit = {
        // Without a connected display, the phone is the monitor again.
        if (monitors?.external.isNullOrEmpty() && phoneMode != PhoneMode.MONITOR) setPhoneMode(PhoneMode.MONITOR)
        updateTouchpadNote()
        showExternal()
    }

    // --- Phone modes (with connected displays) -------------------------------

    /** What the phone's screen is while displays are connected. */
    enum class PhoneMode { MONITOR, TOUCHPAD, DARK }

    @Volatile private var phoneMode = PhoneMode.MONITOR
    private lateinit var touchpad: Touchpad

    private val touchpadPointer = object : Touchpad.Pointer {
        override fun move(dx: Int, dy: Int) {
            x?.moveBy(dx, dy)
        }
        override fun button(button: Int, down: Boolean) {
            x?.button(button, down)
        }
    }

    private fun choosePhoneMode() {
        val modes = PhoneMode.values()
        val labels = arrayOf(
            "Monitor: part of the desktop",
            "Touchpad and keyboard",
            "Dark: desktop only on the connected display",
        )
        // The desktop's own theme is a bare one; the dialog looks like Android's.
        android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Phone screen")
            .setSingleChoiceItems(labels, modes.indexOf(phoneMode)) { dialog, which ->
                dialog.dismiss()
                setPhoneMode(modes[which])
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun setPhoneMode(wanted: PhoneMode) {
        val m = monitors ?: return
        val mode = if (m.external.isEmpty()) PhoneMode.MONITOR else wanted
        val was = phoneMode
        phoneMode = mode
        m.phoneShown = mode == PhoneMode.MONITOR
        touchpad.visibility = if (mode == PhoneMode.MONITOR) android.view.View.GONE else android.view.View.VISIBLE
        touchpad.dark = mode == PhoneMode.DARK
        toolbar.visibility = if (mode == PhoneMode.DARK) android.view.View.GONE else android.view.View.VISIBLE
        if (mode == PhoneMode.DARK && keyboardShown) toggleKeyboard()
        // Black at the lowest brightness: next to nothing on an OLED screen.
        window.attributes = window.attributes.apply {
            screenBrightness = if (mode == PhoneMode.DARK) 0f
            else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
        if (mode == PhoneMode.MONITOR) surface.releasePointerCapture() else surface.requestPointerCapture()
        updateTouchpadNote()
        if (was != mode) {
            if (was == PhoneMode.MONITOR) releaseAllInput()
            markDirty()
        }
    }

    private fun updateTouchpadNote() {
        val names = monitors?.external?.values?.joinToString(", ") { it.name }.orEmpty()
        touchpad.note = if (names.isEmpty()) "" else "The desktop is on: $names"
    }

    /** A caught mouse (pointer capture): relative motion, buttons, wheel. */
    private fun onCapturedPointer(e: MotionEvent): Boolean {
        val client = x ?: return true
        if (shielded) return true
        if (e.actionMasked == MotionEvent.ACTION_SCROLL) {
            val v = e.getAxisValue(MotionEvent.AXIS_VSCROLL)
            val hs = e.getAxisValue(MotionEvent.AXIS_HSCROLL)
            if (v != 0f) click(client, if (v > 0) 4 else 5)
            if (hs != 0f) click(client, if (hs > 0) 7 else 6)
            return true
        }
        val dx = e.getAxisValue(MotionEvent.AXIS_RELATIVE_X)
        val dy = e.getAxisValue(MotionEvent.AXIS_RELATIVE_Y)
        if (dx != 0f || dy != 0f) client.moveBy(dx.roundToIntKeepSign(), dy.roundToIntKeepSign())
        val state = e.buttonState
        for ((mask, xButton) in BUTTONS) {
            val was = buttons and mask != 0
            val now = state and mask != 0
            if (was != now) client.button(xButton, now)
        }
        buttons = state
        return true
    }

    /** At least one pixel for any motion, so slow moves are not lost. */
    private fun Float.roundToIntKeepSign(): Int {
        val r = kotlin.math.round(this).toInt()
        return if (r == 0 && this != 0f) (if (this > 0) 1 else -1) else r
    }

    /** Shown unlocked here: a locked machine's desktop may go onto connected displays too. */
    private fun showExternal() {
        if (running && !shielded) Virtola.runner(this).externalScreens(machineId)?.unlocked()
    }

    private val onLayout: (Map<Int, Rect>) -> Unit = { layout ->
        layout[0]?.let { r ->
            if (r != src) {
                src = Rect(r)
                runOnUiThread(::relayout)
            }
        }
    }

    @Volatile private var x: X11Client? = null
    @Volatile private var holder: SurfaceHolder? = null
    @Volatile private var running = false
    /**
     * The one thread drawing the desktop. A newer one waits for the one it
     * replaces to end, so only one ever holds the surface and [surfaceInUse].
     */
    @Volatile private var renderThread: Thread? = null
    private val lock = Object()
    @Volatile private var dirty = true
    /** When [dirty] last became true (uptime ms). */
    @Volatile private var dirtySince = 0L
    /** When the last frame reached the screen (uptime ms). */
    @Volatile private var shownAt = 0L
    /** Screen area changed since the last frame; guarded by [lock]. */
    private val changed = Rect()
    /** The render thread still draws into the surface; guarded by [lock]. */
    private var surfaceInUse = false

    private val frameStats = FrameStats()

    /** Where the X screen is drawn inside the view (letterboxed, zoomed, moved). */
    @Volatile private var dst = Rect()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Volume keys set the media volume the machine's sound plays at,
        // also while it is silent (otherwise they would set the ringer).
        volumeControlStream = android.media.AudioManager.STREAM_MUSIC
        machineId = intent.getStringExtra(EXTRA_MACHINE) ?: return finish()
        val runner = Virtola.runner(this)
        session = runner.session(machineId) ?: run {
            Toast.makeText(this, "The machine is not running.", Toast.LENGTH_SHORT).show()
            return finish()
        }
        NotificationBridge.tapped(intent)
        socketFile = runner.xSocket(machineId, session)
        fbFile = runner.framebuffer(machineId, session)
        xServer = runner.xServer(machineId)?.also { it.screenListeners += onScreen }
        screen = runner.screen(machineId)
        src = Rect(0, 0, session.width, session.height)
        monitors = runner.monitors(machineId)?.also {
            it.layoutListeners += onLayout
            it.displayListeners += onDisplays
            onLayout(it.layout)
        }

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        surface = DesktopSurface(this).apply {
            isFocusable = true
            isFocusableInTouchMode = true
            // The X server draws its own cursor into the framebuffer.
            pointerIcon = PointerIcon.getSystemIcon(context, PointerIcon.TYPE_NULL)
            holder.addCallback(this@DesktopActivity)
            setOnTouchListener { _, e -> onPointer(e) }
            setOnGenericMotionListener { _, e -> onPointer(e) }
            typingTarget = typing
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> relayout() }
        }
        touchpad = Touchpad(this, touchpadPointer) { setPhoneMode(PhoneMode.TOUCHPAD) }
            .apply { visibility = android.view.View.GONE }
        // A mouse at the phone, caught while the phone is no monitor: it
        // moves the pointer across all of them.
        surface.setOnCapturedPointerListener { _, e -> onCapturedPointer(e) }
        extraKeys = ExtraKeysBar(this) { keysym -> x?.let { tapKeysym(it, keysym) } }
            .apply { visibility = android.view.View.GONE }
        toolbar = DesktopToolbar(
            this,
            listOf(
                DesktopToolbar.Action(R.drawable.ic_desktop_keyboard, "Keyboard", { keyboardShown }) {
                    toggleKeyboard()
                },
                DesktopToolbar.Action(R.drawable.ic_desktop_move, "Zoom and move", { moveMode }) {
                    toggleMoveMode()
                },
                DesktopToolbar.Action(R.drawable.ic_desktop_fit, "Fit to screen") { fitToScreen() },
                DesktopToolbar.Action(
                    R.drawable.ic_desktop_phone_mode,
                    "Phone screen",
                    { phoneMode != PhoneMode.MONITOR },
                    { monitors?.external?.isNotEmpty() == true },
                ) { choosePhoneMode() },
                DesktopToolbar.Action(R.drawable.ic_desktop_machines, "Machines") { showMachines() },
            ),
        ) { down -> x?.let { click(it, if (down) 5 else 4) } }
        locked = intent.getBooleanExtra(EXTRA_LOCKED, false)
        // Opened from the notification: a locked machine was not unlocked in
        // the app first, so it asks right away (see onStart).
        if (locked && intent.getBooleanExtra(EXTRA_UNLOCK_FIRST, false)) {
            awaySince = android.os.SystemClock.elapsedRealtime() - RELOCK_AFTER_MS
        }
        shield = android.view.View(this).apply {
            setBackgroundColor(android.graphics.Color.BLACK)
            visibility = android.view.View.GONE
            // Swallows all input while the desktop is hidden.
            setOnTouchListener { _, _ -> true }
            setOnGenericMotionListener { _, _ -> true }
        }
        val root = android.widget.FrameLayout(this).apply {
            addView(surface, matchParent())
            addView(touchpad, matchParent())
            addView(toolbar, matchParent())
            addView(extraKeys, bottomBar())
            addView(shield, matchParent())
        }
        setContentView(root)
        watchKeyboard(root)
        // The phone stayed off the desktop since the last time: it still is.
        if (monitors?.phoneShown == false) setPhoneMode(PhoneMode.TOUCHPAD)
        if (locked && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            // No picture of the desktop in the recent apps screen.
            setRecentsScreenshotEnabled(false)
        }
        surface.requestFocus()
        hideSystemBars()
    }

    // --- Locking -------------------------------------------------------------

    /** Whether the machine asks for unlocking again after a while away. */
    private var locked = false
    private lateinit var shield: android.view.View
    private var awaySince = 0L

    /**
     * Back to the machine list; the machine keeps running. Also when the
     * desktop was opened from the notification, without the list below it.
     */
    private fun showMachines() {
        startActivity(
            android.content.Intent(this, MainActivity::class.java).addFlags(
                android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP,
            ),
        )
        finish()
    }

    override fun onStop() {
        if (locked) awaySince = android.os.SystemClock.elapsedRealtime()
        super.onStop()
    }

    /** The top focus back (DeX took it): the desktop may then show on connected displays. */
    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        if (isTopResumedActivity) showExternal()
    }

    /**
     * Takes the top focus back from DeX on a display just connected, as
     * Android shows the desktop there only while this has it: brought to
     * the front again, where it already is.
     */
    private fun takeFocusBack() {
        Log.i(TAG, "$machineId: taking the focus back to show on a connected display")
        startActivity(
            android.content.Intent(this, DesktopActivity::class.java)
                .putExtra(EXTRA_MACHINE, machineId)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP or android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
        )
    }

    /** From the notification while showing: another machine shows anew. */
    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        NotificationBridge.tapped(intent)
        if (intent.getStringExtra(EXTRA_MACHINE) != machineId) {
            setIntent(intent)
            recreate()
        }
    }

    override fun onStart() {
        super.onStart()
        val away = android.os.SystemClock.elapsedRealtime() - awaySince
        if (!locked || awaySince == 0L || away < RELOCK_AFTER_MS || shield.visibility == android.view.View.VISIBLE) return
        shield.visibility = android.view.View.VISIBLE
        releaseAllInput()
        UserAuth.authenticate(this, "Unlock the machine", null) { ok ->
            if (ok) {
                shield.visibility = android.view.View.GONE
                showExternal()
            } else {
                finish()
            }
        }
    }

    private val shielded get() = shield.visibility == android.view.View.VISIBLE

    @Deprecated("Needed for the screen lock prompt before Android 11")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        if (UserAuth.onActivityResult(requestCode, resultCode)) return
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
    }

    private fun hideSystemBars() {
        window.insetsController?.apply {
            hide(WindowInsets.Type.systemBars())
            systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    // --- Clipboard ---------------------------------------------------------

    private val clipboard by lazy { getSystemService(ClipboardManager::class.java) }

    /** Last text both sides agree on, so a change is not sent back and forth. */
    private var lastClipText: String? = null

    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener {
        x?.let(::clipboardToLinux)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // Android lets only the focused app read the clipboard.
        if (hasFocus) x?.let(::clipboardToLinux)
    }

    private fun clipboardToLinux(client: X11Client) {
        val text = runCatching {
            clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
        }.getOrNull()
        if (text.isNullOrEmpty() || text == lastClipText) return
        lastClipText = text
        runCatching { client.offerClipboard(text) }
            .onSuccess { if (!it) Log.i(TAG, "Clipboard text too large for X") }
    }

    private fun clipboardFromLinux(text: String) {
        if (text.isEmpty() || text == lastClipText) return
        lastClipText = text
        runCatching { clipboard.setPrimaryClip(ClipData.newPlainText("Linux", text)) }
    }

    // --- Microphone, camera, location, Bluetooth ----------------------------

    /** Asked for when a program in the machine first uses the device. */
    private fun askFor(permission: String) = runOnUiThread {
        if (isFinishing) return@runOnUiThread
        // Location: both, so that Android lets the user pick exact or approximate.
        // Bluetooth: "Nearby devices", connect and scan together.
        val asked = when {
            permission == LocationBridge.permission -> LocationBridge.permissions
            BluetoothBridge.asks(permission) -> BluetoothBridge.permissions
            else -> arrayOf(permission)
        }
        requestPermissions(asked, REQUEST_DEVICE)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_DEVICE && PackageManager.PERMISSION_GRANTED in grantResults) {
            ContainerService.allowDevices(this)
        }
    }

    override fun onResume() {
        super.onResume()
        clipboard.addPrimaryClipChangedListener(clipListener)
        MachineServices.askFor = { askFor(it) }
        NotificationBridge.visibleMachine = machineId
        if (MachineServices.foregroundTypes(this) != 0) ContainerService.allowDevices(this)
        running = true
        Virtola.runner(this).externalScreens(machineId)?.onRefused = ::takeFocusBack
        showExternal()
        shownAt = android.os.SystemClock.uptimeMillis()
        val previous = renderThread
        Thread { awaitEnd(previous); renderLoop() }.apply { name = "desktop-render" }.also {
            renderThread = it
            it.start()
            Thread { watchRendering(it) }.apply { name = "desktop-watchdog"; isDaemon = true }.start()
        }
    }

    /** Waits for [render], an older render thread, to let go of everything. */
    private fun awaitEnd(render: Thread?) {
        if (render == null) return
        render.join(STALL_MS)
        if (render.isAlive) {
            Log.w(TAG, "Previous render thread still busy:\n" +
                render.stackTrace.take(25).joinToString("\n") { "    at $it" })
            render.join()
        }
    }

    /**
     * Logs where drawing [render] got stuck when the picture stops changing:
     * a change waits to be drawn, or the pointer moved (the X server draws
     * it into the screen) without anything drawn since.
     */
    private fun watchRendering(render: Thread) {
        var reported = false
        while (running && renderThread === render) {
            Thread.sleep(1000)
            val now = android.os.SystemClock.uptimeMillis()
            val shown = shownAt
            val waiting = dirty && holder != null && now - dirtySince > STALL_MS && dirtySince > shown
            val moved = x?.movedAt ?: 0L
            val unanswered = moved - shown > STALL_MS
            if (!waiting && !unanswered) {
                reported = false
                continue
            }
            if (reported) continue
            reported = true
            val stacks = Thread.getAllStackTraces().filterKeys { it.name in WATCHED_THREADS }
                .entries.joinToString("\n") { (t, s) ->
                    "${t.name} (${t.state}):\n" + s.take(25).joinToString("\n") { "    at $it" }
                }
            Log.w(TAG, "Desktop stalled: last frame ${now - shown} ms ago, change waiting " +
                "${if (dirty) now - dirtySince else 0} ms, pointer moved ${if (moved > 0) now - moved else -1} ms ago, " +
                "render thread alive=${render.isAlive}\n$stacks")
        }
    }

    override fun onPause() {
        Virtola.runner(this).externalScreens(machineId)?.let { if (it.onRefused == ::takeFocusBack) it.onRefused = null }
        clipboard.removePrimaryClipChangedListener(clipListener)
        MachineServices.askFor = null
        if (NotificationBridge.visibleMachine == machineId) NotificationBridge.visibleMachine = null
        running = false
        synchronized(lock) { lock.notifyAll() }
        // The render thread ends by itself; the next one waits for that.
        handler.removeCallbacks(longPress)
        touchPending = false
        releaseAllInput()
        super.onPause()
    }

    override fun onDestroy() {
        xServer?.screenListeners?.remove(onScreen)
        monitors?.layoutListeners?.remove(onLayout)
        monitors?.displayListeners?.remove(onDisplays)
        x?.close()
        x = null
        super.onDestroy()
    }

    // --- Surface -----------------------------------------------------------

    override fun surfaceCreated(h: SurfaceHolder) {
        holder = h
        markDirty()
    }

    override fun surfaceChanged(h: SurfaceHolder, format: Int, width: Int, height: Int) {
        holder = h
        relayout()
    }

    override fun surfaceDestroyed(h: SurfaceHolder) {
        // OpenGL should let go of the surface before this returns. The wait is
        // bounded, as the main thread must not hang on a stuck renderer (in an X
        // request, say). Past it the EGL surface keeps the window alive but
        // abandoned: drawing fails, the swap reports it and the renderer
        // detaches, and the next round, seeing no holder, releases it.
        synchronized(lock) {
            holder = null
            lock.notifyAll()
            val until = System.currentTimeMillis() + SURFACE_RELEASE_MS
            while (surfaceInUse && System.currentTimeMillis() < until) lock.wait(50)
            if (surfaceInUse) Log.w(TAG, "Surface destroyed while the renderer still holds it")
        }
    }

    private fun markDirty() {
        dirty = true
        synchronized(lock) { lock.notifyAll() }
    }

    // --- Rendering ---------------------------------------------------------

    /** The screen's size and, from the framebuffer file, its pixels. */
    private class Framebuffer(val width: Int, val height: Int, val pixels: ByteBuffer?)

    /** Maps the Xvfb framebuffer (XWD file: big-endian header, then BGRX pixels). */
    private fun mapFramebuffer(): Framebuffer? {
        if (!fbFile.exists()) return null
        RandomAccessFile(fbFile, "r").use { file ->
            val map = file.channel.map(FileChannel.MapMode.READ_ONLY, 0, file.length())
            val h = map.duplicate().order(ByteOrder.BIG_ENDIAN)
            val headerSize = h.getInt(0)
            val width = h.getInt(4 * 4)
            val height = h.getInt(5 * 4)
            val bitsPerPixel = h.getInt(11 * 4)
            val bytesPerLine = h.getInt(12 * 4)
            val colors = h.getInt(19 * 4)
            val offset = headerSize + colors * 12
            if (bitsPerPixel != 32 || bytesPerLine != width * 4) {
                Log.w(TAG, "Unsupported framebuffer: ${bitsPerPixel}bpp, $bytesPerLine bytes/line")
                return null
            }
            if (offset + bytesPerLine.toLong() * height > file.length()) return null
            val pixels = map.duplicate().apply {
                position(offset)
                limit(offset + bytesPerLine * height)
            }.slice()
            return Framebuffer(width, height, pixels)
        }
    }

    private fun connectX(): X11Client? = runCatching {
        X11Client.connect(socketFile.path).also { client ->
            client.onDamage = { x, y, w, h ->
                frameStats.damaged()
                synchronized(lock) {
                    changed.union(x, y, x + w, y + h)
                    if (!dirty) {
                        dirtySince = android.os.SystemClock.uptimeMillis()
                        dirty = true
                        lock.notifyAll()
                    }
                }
            }
            client.onClipboard = { text -> runOnUiThread { clipboardFromLinux(text) } }
            client.onClosed = { runOnUiThread { finish() } }
            client.startEvents()
            runOnUiThread { clipboardToLinux(client) }
        }
    }.onFailure { Log.w(TAG, "X not ready", it) }.getOrNull()

    private fun renderLoop() {
        var fb: Framebuffer? = null
        var gl: DesktopGl? = null
        var canvas: CanvasRenderer? = null
        var lastFrame = 0L
        val area = Rect()

        val runner = Virtola.runner(this)
        try {
            while (running && renderThread === Thread.currentThread()) {
                if (!runner.isRunning(machineId)) {
                    runOnUiThread { finish() }
                    break
                }
                // The screen moved into a new buffer: everything anew.
                if (screenChanged) {
                    screenChanged = false
                    gl?.close()
                    gl = null
                    canvas = null
                    fb = null
                    synchronized(lock) {
                        surfaceInUse = false
                        dirty = true
                        lock.notifyAll()
                    }
                }
                // Xvfb and the session need a moment after the machine starts.
                if (fb == null) fb = screen?.let { Framebuffer(it.width, it.height, null) } ?: mapFramebuffer()
                if (x == null && socketFile.exists()) x = connectX()
                val client = x
                if (fb == null || client == null) {
                    Thread.sleep(250)
                    continue
                }

                synchronized(lock) {
                    val release = holder == null && surfaceInUse
                    // Without DAMAGE events this falls back to ~10 fps polling.
                    if (!release && running && (holder == null || !dirty || phoneMode != PhoneMode.MONITOR)) {
                        lock.wait(if (client.reportsDamage) 1000 else 100)
                    }
                }
                if (!running) break
                val h = holder
                if (h == null) {
                    gl?.detach()
                    synchronized(lock) { surfaceInUse = false; lock.notifyAll() }
                    continue
                }
                // Nothing changed: drawing the same picture again only costs battery.
                if (!dirty && client.reportsDamage) continue
                // The touchpad covers the phone: nothing of the desktop to draw.
                if (phoneMode != PhoneMode.MONITOR) continue

                // Cap at ~60 fps; damage arriving meanwhile is picked up next frame.
                val wait = 16 - (System.currentTimeMillis() - lastFrame)
                if (wait > 0) Thread.sleep(wait)
                lastFrame = System.currentTimeMillis()
                frameStats.frameStarted()

                // Take the reported changes, then subtract (it waits for the
                // server): whatever changes afterwards raises a new event, so
                // nothing is missed. In this order: an event that arrives while
                // the subtract is on its way (the server may send one between
                // the subtract and the reply it waits for) marks the next frame
                // instead of being cleared with this one. Cleared, the server's
                // damage would stay outstanding and, as it only reports a
                // growing area, the picture would freeze.
                synchronized(lock) {
                    dirty = false
                    area.set(changed)
                    changed.setEmpty()
                    if (!client.reportsDamage) area.set(0, 0, fb.width, fb.height)
                }
                client.damageSubtract()
                frameStats.synced()
                // The X server may have kept that waiting long enough for the
                // surface to go: let go of it before touching it again.
                if (holder !== h) {
                    gl?.detach()
                    synchronized(lock) {
                        // The changes taken are still to be drawn, on the next surface.
                        changed.union(area)
                        dirty = true
                        surfaceInUse = false
                        lock.notifyAll()
                    }
                    continue
                }

                if (gl == null && canvas == null) {
                    gl = runCatching { DesktopGl(fb.width, fb.height, screen) }
                        .onFailure { Log.w(TAG, "No OpenGL ES 3, drawing with a canvas", it) }
                        .getOrNull()
                    if (gl == null) canvas = CanvasRenderer(fb.width, fb.height)
                }
                if (dst.isEmpty) runOnUiThread(::relayout)
                if (gl != null) {
                    if (!gl.hasSurface) {
                        // The surface may go away meanwhile; the next round sees that.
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
                    // A hardware buffer is the texture itself.
                    if (gl.needsUpload) {
                        (fb.pixels ?: screen?.read())?.let { gl.upload(it, area) }
                        frameStats.uploaded(area.width().toLong() * area.height())
                    }
                    gl.draw(dst, src)
                    frameStats.drawn()
                    val shown = gl.swap()
                    frameStats.swapped()
                    if (!shown) gl.detach()
                } else {
                    (fb.pixels ?: screen?.read())?.let { canvas?.draw(h, it, area, dst, src) }
                }
                shownAt = android.os.SystemClock.uptimeMillis()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Drawing the desktop failed", e)
        } finally {
            gl?.close()
            synchronized(lock) { surfaceInUse = false; lock.notifyAll() }
        }
    }

    /** Fallback without OpenGL ES 3: copies the whole screen when anything changed. */
    private class CanvasRenderer(width: Int, height: Int) {
        private val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            .apply { setHasAlpha(false) }
        // BGRX -> RGBA: swap red and blue, force opaque. Done by the GPU.
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter = ColorMatrixColorFilter(
                ColorMatrix(
                    floatArrayOf(
                        0f, 0f, 1f, 0f, 0f,
                        0f, 1f, 0f, 0f, 0f,
                        1f, 0f, 0f, 0f, 0f,
                        0f, 0f, 0f, 0f, 255f,
                    ),
                ),
            )
        }

        fun draw(holder: SurfaceHolder, pixels: ByteBuffer, changed: Rect, dst: Rect, src: Rect) {
            if (!changed.isEmpty) {
                pixels.rewind()
                bitmap.copyPixelsFromBuffer(pixels)
            }
            val canvas = runCatching { holder.lockHardwareCanvas() }.getOrNull() ?: return
            try {
                canvas.drawColor(Color.BLACK)
                canvas.drawBitmap(bitmap, src, dst, paint)
            } finally {
                holder.unlockCanvasAndPost(canvas)
            }
        }
    }

    /** Largest rect of [w] x [h]'s aspect ratio, centered, [margin] away from the edges. */
    private fun fitRect(w: Int, h: Int, viewW: Int, viewH: Int, margin: Int): Rect {
        // An external display (DeX) may be smaller than the margin assumes.
        val m = margin.coerceAtMost(minOf(viewW, viewH) / 8)
        val scale = minOf((viewW - 2 * m).toFloat() / w, (viewH - 2 * m).toFloat() / h)
        val dw = (w * scale).toInt()
        val dh = (h * scale).toInt()
        val left = (viewW - dw) / 2
        val top = (viewH - dh) / 2
        return Rect(left, top, left + dw, top + dh)
    }

    // --- Zoom and moving ----------------------------------------------------

    /** 1 = the whole desktop fits the screen. */
    private var zoom = 1f
    /** Top left corner of the (zoomed) desktop in view pixels. */
    private var viewLeft = 0f
    private var viewTop = 0f
    /** Screen space at the bottom taken by the on-screen keyboard and the extra keys. */
    private var bottomInset = 0
    /** One finger moves the desktop instead of the mouse (toolbar switch). */
    private var moveMode = false

    /** Recomputes [dst] after the view, zoom, position or keyboard changed. */
    private fun relayout() {
        val vw = surface.width
        val vh = surface.height
        if (vw == 0 || vh == 0 || !::session.isInitialized) return
        val part = src
        if (part.isEmpty) return
        val base = fitRect(part.width(), part.height(), vw, vh, session.margin)
        val dw = base.width() * zoom
        val dh = base.height() * zoom
        viewLeft = clampAxis(viewLeft, dw, vw.toFloat())
        viewTop = clampAxis(viewTop, dh, (vh - bottomInset).toFloat())
        dst = Rect(viewLeft.toInt(), viewTop.toInt(), (viewLeft + dw).toInt(), (viewTop + dh).toInt())
        markDirty()
    }

    /** Centered if it fits into [space], else no gap at either edge. */
    private fun clampAxis(pos: Float, size: Float, space: Float): Float =
        if (size <= space) (space - size) / 2 else pos.coerceIn(space - size, 0f)

    /** Zooms by [factor], keeping the desktop point under ([fx], [fy]) in place. */
    private fun zoomBy(factor: Float, fx: Float, fy: Float) {
        val r = dst
        if (r.isEmpty) return
        val newZoom = (zoom * factor).coerceIn(1f, MAX_ZOOM)
        val scale = newZoom / zoom
        viewLeft = fx - (fx - r.left) * scale
        viewTop = fy - (fy - r.top) * scale
        zoom = newZoom
        relayout()
    }

    private fun moveBy(dx: Float, dy: Float) {
        viewLeft += dx
        viewTop += dy
        relayout()
    }

    /** Whether part of the desktop is off screen (zoomed, or under the keyboard). */
    private fun canMove(): Boolean {
        val r = dst
        return r.width() > surface.width || r.height() > surface.height - bottomInset
    }

    private fun toggleMoveMode() {
        moveMode = !moveMode
        if (moveMode && !canMove()) zoomBy(2f, surface.width / 2f, surface.height / 2f)
        Toast.makeText(
            this,
            if (moveMode) "Drag to move, pinch to zoom" else "Touch controls the mouse again",
            Toast.LENGTH_SHORT,
        ).show()
    }

    private fun fitToScreen() {
        moveMode = false
        zoom = 1f
        relayout()
    }

    // --- On-screen keyboard --------------------------------------------------

    private val inputMethods by lazy { getSystemService(android.view.inputmethod.InputMethodManager::class.java) }
    private var keyboardShown = false
    /** Last touched point, kept visible when the keyboard opens. */
    private var lastTouchY = -1f

    private fun toggleKeyboard() {
        if (keyboardShown) {
            inputMethods.hideSoftInputFromWindow(surface.windowToken, 0)
        } else {
            surface.requestFocus()
            inputMethods.restartInput(surface)
            inputMethods.showSoftInput(surface, 0)
        }
    }

    /** Follows the on-screen keyboard: extra keys above it, desktop moved up. */
    private fun watchKeyboard(root: android.view.View) {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            // The window keeps its size; the keyboard only covers part of it.
            window.setDecorFitsSystemWindows(false)
        }
        root.setOnApplyWindowInsetsListener { _, insets ->
            val ime = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                insets.getInsets(WindowInsets.Type.ime()).bottom
            } else {
                0
            }
            onKeyboardChanged(ime)
            insets
        }
    }

    private fun onKeyboardChanged(imeHeight: Int) {
        val shown = imeHeight > 0
        if (shown != keyboardShown) {
            keyboardShown = shown
            extraKeys.visibility = if (shown) android.view.View.VISIBLE else android.view.View.GONE
            if (!shown) extraKeys.clearModifiers()
        }
        extraKeys.translationY = -imeHeight.toFloat()
        val barHeight = if (shown) extraKeys.height.takeIf { it > 0 } ?: dp(50) else 0
        val inset = if (shown) imeHeight + barHeight else 0
        if (inset == bottomInset) return
        bottomInset = inset
        // Keep what was touched last (e.g. a terminal prompt) above the keyboard.
        val visibleBottom = surface.height - inset - dp(24)
        if (shown && lastTouchY > visibleBottom) viewTop -= lastTouchY - visibleBottom
        relayout()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private val typing = object : TypingTarget {
        override fun type(text: String) {
            val client = x ?: return
            text.codePoints().forEach { c ->
                when (c) {
                    '\n'.code -> tapKeysym(client, 0xff0d)
                    '\t'.code -> tapKeysym(client, 0xff09)
                    else -> tapKeysym(client, Keysyms.fromUnicode(c))
                }
            }
        }

        override fun backspace(count: Int) {
            val client = x ?: return
            repeat(count) { tapKeysym(client, 0xff08) }
        }

        override fun forwardDelete(count: Int) {
            val client = x ?: return
            repeat(count) { tapKeysym(client, 0xffff) }
        }

        override fun enter() {
            x?.let { tapKeysym(it, 0xff0d) }
        }

        override fun key(event: KeyEvent) {
            if (event.action != KeyEvent.ACTION_DOWN) return
            val client = x ?: return
            val special = Keysyms.special(event.keyCode)
            when {
                special != null && special != 0 && event.keyCode !in Keysyms.MODIFIERS -> tapKeysym(client, special)
                special == null -> {
                    val unicode = event.unicodeChar
                    if (unicode != 0) tapKeysym(client, Keysyms.fromUnicode(unicode))
                }
            }
        }
    }

    /**
     * Presses and releases one key, with the sticky modifiers of the extra
     * keys row; Shift is set to whatever the X keymap needs for the keysym.
     */
    private fun tapKeysym(client: X11Client, keysym: Int) {
        if (shielded) return
        val (code, needShift) = client.keycodeFor(keysym) ?: return
        val modifiers = extraKeys.modifiers.mapNotNull { client.keycodeFor(it)?.first }
        modifiers.forEach { client.key(it, true) }
        keys.syncShift(client, needShift)
        client.key(code, true)
        client.key(code, false)
        keys.syncShift(client, false)
        modifiers.reversed().forEach { client.key(it, false) }
        extraKeys.clearModifiers()
    }

    // --- Pointer input -----------------------------------------------------

    private var buttons = 0
    private var touchDown = false

    // Touch: a tap is a left click, moving drags with the left button, and
    // holding still is a right click (touch has no other way to open menus).
    // Two fingers zoom (pinch) and move the zoomed desktop; on the unzoomed
    // desktop, moving two fingers up or down scrolls.
    private val touchSlop by lazy { ViewConfiguration.get(this).scaledTouchSlop }
    private val handler = Handler(Looper.getMainLooper())
    /** Finger down, not yet decided between tap, drag and long press. */
    private var touchPending = false
    private var longPressed = false
    private var downX = 0f
    private var downY = 0f
    private var downPx = 0
    private var downPy = 0
    /** One finger is moving the desktop (move mode). */
    private var panning = false
    private var lastX = 0f
    private var lastY = 0f

    /** Two-finger gesture in progress; lasts until all fingers are up. */
    private var gesture = false
    private var gestureZooming = false
    private var startSpan = 0f
    private var lastSpan = 0f
    private var lastFocusX = 0f
    private var lastFocusY = 0f
    private var scrollRest = 0f

    private val longPress = Runnable {
        if (!touchPending) return@Runnable
        touchPending = false
        longPressed = true
        x?.let { client ->
            client.motion(downPx, downPy)
            click(client, 3)
        }
        surface.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
    }

    private fun span(e: MotionEvent): Float =
        if (e.pointerCount < 2) 0f else hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1))

    private fun focusX(e: MotionEvent) = if (e.pointerCount < 2) e.x else (e.getX(0) + e.getX(1)) / 2
    private fun focusY(e: MotionEvent) = if (e.pointerCount < 2) e.y else (e.getY(0) + e.getY(1)) / 2

    private fun onTwoFingers(client: X11Client, e: MotionEvent) {
        when (e.actionMasked) {
            MotionEvent.ACTION_POINTER_DOWN -> if (e.pointerCount == 2) {
                // Whatever the first finger started is called off.
                handler.removeCallbacks(longPress)
                touchPending = false
                panning = false
                if (touchDown) {
                    touchDown = false
                    client.button(1, false)
                }
                gesture = true
                gestureZooming = false
                startSpan = span(e)
                lastSpan = startSpan
                lastFocusX = focusX(e)
                lastFocusY = focusY(e)
                scrollRest = 0f
            }
            MotionEvent.ACTION_MOVE -> if (e.pointerCount >= 2) {
                val sp = span(e)
                val fx = focusX(e)
                val fy = focusY(e)
                if (!gestureZooming && kotlin.math.abs(sp - startSpan) > touchSlop * 2) gestureZooming = true
                if (gestureZooming && lastSpan > 0f && sp > 0f) zoomBy(sp / lastSpan, fx, fy)
                if (canMove()) {
                    moveBy(fx - lastFocusX, fy - lastFocusY)
                } else if (!gestureZooming) {
                    scrollRest += fy - lastFocusY
                    val step = dp(SCROLL_STEP_DP).toFloat()
                    while (kotlin.math.abs(scrollRest) >= step) {
                        // Fingers moving up scroll the content down, as on Android.
                        click(client, if (scrollRest < 0) 5 else 4)
                        scrollRest -= kotlin.math.sign(scrollRest) * step
                    }
                }
                lastSpan = sp
                lastFocusX = fx
                lastFocusY = fy
            }
            MotionEvent.ACTION_POINTER_UP -> {
                // The remaining finger continues the gesture from where it is.
                val up = e.actionIndex
                val rest = (0 until e.pointerCount).filter { it != up }
                if (rest.size >= 2) {
                    lastFocusX = (e.getX(rest[0]) + e.getX(rest[1])) / 2
                    lastFocusY = (e.getY(rest[0]) + e.getY(rest[1])) / 2
                    lastSpan = hypot(e.getX(rest[0]) - e.getX(rest[1]), e.getY(rest[0]) - e.getY(rest[1]))
                }
            }
        }
    }

    private fun onTouch(client: X11Client, e: MotionEvent, px: Int, py: Int) {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) {
            gesture = false
            lastTouchY = e.y
        }
        if (gesture || e.pointerCount > 1 || e.actionMasked == MotionEvent.ACTION_POINTER_DOWN ||
            e.actionMasked == MotionEvent.ACTION_POINTER_UP
        ) {
            if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) {
                gesture = false
            } else {
                onTwoFingers(client, e)
            }
            return
        }
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touchPending = true
                longPressed = false
                panning = false
                downX = e.x
                downY = e.y
                lastX = e.x
                lastY = e.y
                downPx = px
                downPy = py
                if (!moveMode) client.motion(px, py)
                handler.postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
            }
            MotionEvent.ACTION_MOVE -> {
                if (touchPending && hypot(e.x - downX, e.y - downY) > touchSlop) {
                    touchPending = false
                    handler.removeCallbacks(longPress)
                    if (moveMode) {
                        panning = true
                    } else {
                        // A drag: press where the finger went down, then follow it.
                        touchDown = true
                        client.button(1, true)
                    }
                }
                if (panning) moveBy(e.x - lastX, e.y - lastY)
                if (touchDown) client.motion(px, py)
                lastX = e.x
                lastY = e.y
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(longPress)
                if (touchPending) {
                    touchPending = false
                    if (e.actionMasked == MotionEvent.ACTION_UP) {
                        client.motion(px, py)
                        click(client, 1)
                    }
                } else if (touchDown) {
                    touchDown = false
                    client.motion(px, py)
                    client.button(1, false)
                }
                panning = false
                lastTouchY = e.y
            }
        }
    }

    private fun onPointer(e: MotionEvent): Boolean {
        if (toolbar.isMenuOpen && e.actionMasked == MotionEvent.ACTION_DOWN) toolbar.closeMenu()
        val client = x ?: return true
        val r = dst
        if (r.width() == 0) return true
        val s = src
        val px = s.left + ((e.x - r.left) * s.width() / r.width()).toInt().coerceIn(0, s.width() - 1)
        val py = s.top + ((e.y - r.top) * s.height() / r.height()).toInt().coerceIn(0, s.height() - 1)

        if (e.actionMasked == MotionEvent.ACTION_SCROLL) {
            val v = e.getAxisValue(MotionEvent.AXIS_VSCROLL)
            val hs = e.getAxisValue(MotionEvent.AXIS_HSCROLL)
            client.motion(px, py)
            if (v != 0f) click(client, if (v > 0) 4 else 5)
            if (hs != 0f) click(client, if (hs > 0) 7 else 6)
            return true
        }

        val finger = e.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER
        if (finger) {
            onTouch(client, e, px, py)
            return true
        }

        // Mouse, touchpad or stylus: absolute position plus button state.
        client.motion(px, py)
        val state = e.buttonState
        for ((mask, xButton) in BUTTONS) {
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

    // --- Keyboard ----------------------------------------------------------

    private val keys = KeyForwarder()

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        // A mouse right click arrives as BACK; it is handled as a button.
        if (e.keyCode == KeyEvent.KEYCODE_BACK && e.isFromSource(InputDevice.SOURCE_MOUSE)) return true
        // The system back key/gesture leaves the desktop; the machine keeps running.
        if (e.keyCode == KeyEvent.KEYCODE_BACK) return super.dispatchKeyEvent(e)
        // The phone's volume keys change the volume the machine plays at.
        if (e.keyCode in VOLUME_KEYS) return super.dispatchKeyEvent(e)
        if (shielded) return true
        // Game controllers go to the machine as controllers (GamepadBridge).
        if (GamepadBridge.key(e)) return true
        val client = x ?: return true
        keys.forward(client, e)
        return true
    }

    override fun dispatchGenericMotionEvent(e: MotionEvent): Boolean {
        if (!shielded && GamepadBridge.motion(e)) return true
        return super.dispatchGenericMotionEvent(e)
    }

    /**
     * Avoids keys or buttons stuck down in X when the activity loses focus.
     * On the UI thread, in order with the key and touch events.
     */
    private fun releaseAllInput() {
        val client = x ?: return
        // A connection already gone has nothing held.
        runCatching {
            keys.release(client)
            for ((mask, b) in BUTTONS) if (buttons and mask != 0) client.button(b, false)
            if (touchDown) client.button(1, false)
        }
        buttons = 0
        touchDown = false
    }

    companion object {
        val VOLUME_KEYS = setOf(
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE,
        )

        const val EXTRA_MACHINE = "machine"
        /** Time without a new frame that [watchRendering] reports. */
        private const val STALL_MS = 3000L
        /** How long the main thread waits for the renderer to let go of a surface. */
        private const val SURFACE_RELEASE_MS = 1000L
        private val WATCHED_THREADS = setOf("desktop-render", "x11-events")

        const val EXTRA_LOCKED = "locked"
        /** Ask to unlock a locked machine before showing it. */
        const val EXTRA_UNLOCK_FIRST = "unlockFirst"

        /** Opens the desktop of a running machine, e.g. from the notification. */
        fun intent(context: android.content.Context, machine: MachineRunner.Active) =
            android.content.Intent(context, DesktopActivity::class.java)
                .putExtra(EXTRA_MACHINE, machine.id)
                .putExtra(EXTRA_LOCKED, machine.locked)
                .putExtra(EXTRA_UNLOCK_FIRST, true)
                .addFlags(
                    android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                        android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP,
                )
        /** Time away after which a locked machine asks for unlocking again. */
        private const val RELOCK_AFTER_MS = 60_000L
        private const val REQUEST_DEVICE = 1
        private const val TAG = "VirtolaDesktop"
        private const val MAX_ZOOM = 5f
        /** Finger travel for one scroll wheel step. */
        private const val SCROLL_STEP_DP = 24

        val BUTTONS = listOf(
            MotionEvent.BUTTON_PRIMARY to 1,
            MotionEvent.BUTTON_TERTIARY to 2,
            MotionEvent.BUTTON_SECONDARY to 3,
            MotionEvent.BUTTON_BACK to 8,
            MotionEvent.BUTTON_FORWARD to 9,
        )
    }
}

/** Android key codes and characters to X keysyms. */
object Keysyms {
    const val SHIFT_L = 0xffe1
    const val SHIFT_R = 0xffe2

    val MODIFIERS = setOf(
        KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SHIFT_RIGHT,
        KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_CTRL_RIGHT,
        KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_META_LEFT, KeyEvent.KEYCODE_META_RIGHT,
    )

    /** Keysym for a non-printable key, 0 to ignore it, null if it is printable. */
    fun special(keyCode: Int): Int? = when (keyCode) {
        KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> 0xff0d
        KeyEvent.KEYCODE_DEL -> 0xff08
        KeyEvent.KEYCODE_FORWARD_DEL -> 0xffff
        KeyEvent.KEYCODE_TAB -> 0xff09
        KeyEvent.KEYCODE_ESCAPE -> 0xff1b
        KeyEvent.KEYCODE_DPAD_LEFT -> 0xff51
        KeyEvent.KEYCODE_DPAD_UP -> 0xff52
        KeyEvent.KEYCODE_DPAD_RIGHT -> 0xff53
        KeyEvent.KEYCODE_DPAD_DOWN -> 0xff54
        KeyEvent.KEYCODE_MOVE_HOME -> 0xff50
        KeyEvent.KEYCODE_MOVE_END -> 0xff57
        KeyEvent.KEYCODE_PAGE_UP -> 0xff55
        KeyEvent.KEYCODE_PAGE_DOWN -> 0xff56
        KeyEvent.KEYCODE_INSERT -> 0xff63
        KeyEvent.KEYCODE_SYSRQ -> 0xff61
        KeyEvent.KEYCODE_BREAK -> 0xff13
        KeyEvent.KEYCODE_MENU -> 0xff67
        in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 -> 0xffbe + (keyCode - KeyEvent.KEYCODE_F1)
        KeyEvent.KEYCODE_SHIFT_LEFT -> SHIFT_L
        KeyEvent.KEYCODE_SHIFT_RIGHT -> SHIFT_R
        KeyEvent.KEYCODE_CTRL_LEFT -> 0xffe3
        KeyEvent.KEYCODE_CTRL_RIGHT -> 0xffe4
        KeyEvent.KEYCODE_ALT_LEFT -> 0xffe9
        KeyEvent.KEYCODE_META_LEFT -> 0xffeb
        KeyEvent.KEYCODE_META_RIGHT -> 0xffec
        // AltGr and Caps Lock already shape the characters Android reports.
        KeyEvent.KEYCODE_ALT_RIGHT, KeyEvent.KEYCODE_CAPS_LOCK -> 0
        else -> null
    }

    /** Latin-1 characters are their own keysym; others use the Unicode range. */
    fun fromUnicode(c: Int): Int = when (c) {
        in 0x20..0x7e, in 0xa0..0xff -> c
        else -> 0x01000000 or c
    }
}
