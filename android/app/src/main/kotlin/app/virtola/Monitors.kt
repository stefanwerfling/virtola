package app.virtola

import android.content.Context
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import java.io.Closeable
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The monitors of a machine's desktop: output 0 is the phone's screen, the
 * others are displays connected to the phone (HDMI, a USB-C hub, Miracast).
 * Tells the X server which there are, as a PC learns of plugged-in
 * monitors; the window manager in the machine (Cinnamon) then arranges them,
 * and the screen grows to hold them all. Where each one ended up ([layout])
 * is for what shows them: DesktopActivity the phone's part, ExternalScreens
 * the others.
 *
 * X side: native/xserver/android.patch, hw/vfb/InitOutput.c, which reads
 * _VIRTOLA_OUTPUTS and writes _VIRTOLA_LAYOUT.
 */
class Monitors(
    context: Context,
    private val id: String,
    private val socket: File,
    phoneWidth: Int,
    phoneHeight: Int,
) : Closeable {

    /** A monitor as the X server gets it. */
    data class Output(
        val index: Int,
        val width: Int,
        val height: Int,
        val mmWidth: Int,
        val mmHeight: Int,
        /** Tells monitors apart, so Cinnamon remembers where each one goes. */
        val serial: Int,
        val name: String,
    ) {
        fun line() = "$index $width $height $mmWidth $mmHeight ${Integer.toHexString(serial)} $name"
    }

    private val app = context.applicationContext
    private val displays = app.getSystemService(DisplayManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var closed = false
    @Volatile private var x: X11Client? = null

    private val phone = Output(0, phoneWidth, phoneHeight, mm(phoneWidth, X_DPI), mm(phoneHeight, X_DPI), 0, "Phone")

    /** Android display id -> output index; on the main thread. */
    private val slots = LinkedHashMap<Int, Int>()

    /** The connected displays by output index; changed on the main thread. */
    @Volatile var external: Map<Int, Display> = emptyMap()
        private set

    /**
     * Whether the phone's screen is a monitor of the desktop. Off (touchpad
     * or dark phone), the desktop is only on the connected displays; with
     * none connected, the phone always shows it.
     */
    @Volatile var phoneShown = true
        set(value) {
            field = value
            main.post(::send)
        }

    /** Where each lit output is on the X screen; output 0 until the server says more. */
    @Volatile var layout: Map<Int, Rect> = mapOf(0 to Rect(0, 0, phoneWidth, phoneHeight))
        private set

    /** Called (on a background thread) with each new [layout]. */
    val layoutListeners = CopyOnWriteArrayList<(Map<Int, Rect>) -> Unit>()

    /** Called on the main thread when displays come or go ([external]). */
    val displayListeners = CopyOnWriteArrayList<() -> Unit>()

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = refresh()
        override fun onDisplayRemoved(displayId: Int) = refresh()
        override fun onDisplayChanged(displayId: Int) = refresh()
    }

    init {
        Thread(::connect).apply { name = "monitors-$id"; isDaemon = true }.start()
        main.post {
            if (closed) return@post
            displays.registerDisplayListener(displayListener, main)
            refresh()
        }
    }

    private fun connect() {
        val until = System.currentTimeMillis() + CONNECT_TIMEOUT_MS
        while (!closed && System.currentTimeMillis() < until) {
            if (socket.exists()) {
                val client = runCatching {
                    X11Client.connect(socket.path, desktop = false).apply {
                        onLayout = ::onLayout
                        watchLayout()
                        startEvents()
                    }
                }.onFailure { Log.d(TAG, "$id: X not ready yet", it) }.getOrNull()
                if (client != null) {
                    if (closed) return client.close()
                    x = client
                    main.post(::send)
                    return
                }
            }
            Thread.sleep(250)
        }
        if (!closed) Log.w(TAG, "$id: no connection to the X server; one monitor only")
    }

    private fun onLayout(text: String) {
        val parsed = parseLayout(text).mapValues { (_, r) -> Rect(r[0], r[1], r[2], r[3]) }
        // Empty while the server has not written it yet: keep the phone's.
        if (parsed.isEmpty() || parsed == layout) return
        layout = parsed
        Log.i(TAG, "$id: monitors ${parsed.entries.joinToString { (i, r) -> "$i at ${r.toShortString()}" }}")
        layoutListeners.forEach { runCatching { it(parsed) }.onFailure { e -> Log.w(TAG, "Layout listener failed", e) } }
    }

    /** Takes the connected displays: each keeps its output while it stays. */
    private fun refresh() {
        if (closed) return
        val now = displays.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
            .filter { it.displayId != Display.DEFAULT_DISPLAY && it.isValid && it.state != Display.STATE_OFF }
            .associateBy { it.displayId }
        slots.keys.retainAll(now.keys)
        for (displayId in now.keys) {
            if (displayId in slots) continue
            val free = (1 until MAX_OUTPUTS).firstOrNull { it !in slots.values } ?: break
            slots[displayId] = free
        }
        val next = slots.entries.associate { (displayId, index) -> index to now.getValue(displayId) }
        val changed = next.keys != external.keys || next.any { (i, d) -> external[i]?.displayId != d.displayId }
        external = next
        send()
        if (changed) displayListeners.forEach { it() }
    }

    /** Tells the X server the current outputs; on the main thread. */
    private fun send() {
        val client = x ?: return
        val lines = (if (phoneShown || external.isEmpty()) listOf(phone) else emptyList()) + external.map { (index, display) -> output(index, display) }
        val text = lines.joinToString("\n") { it.line() } + "\n"
        if (text == sent) return
        runCatching { client.setOutputs(text) }
            .onSuccess {
                sent = text
                Log.i(TAG, "$id: outputs\n$text")
            }
            .onFailure { Log.w(TAG, "$id: cannot tell the X server the monitors", it) }
    }

    private var sent: String? = null

    /**
     * The X screen's part for [display]: its own size, made smaller to at
     * most [MAX_LONG_SIDE] on the longer side (the phone draws and sends
     * every pixel; the display scales up).
     */
    private fun output(index: Int, display: Display): Output {
        val mode = display.mode
        var w = maxOf(mode.physicalWidth, mode.physicalHeight)
        var h = minOf(mode.physicalWidth, mode.physicalHeight)
        // Upright displays stay upright.
        if (mode.physicalHeight > mode.physicalWidth) w = h.also { h = w }
        val scale = minOf(1f, MAX_LONG_SIDE.toFloat() / maxOf(w, h))
        val sw = (w * scale).toInt() and 1.inv()
        val sh = (h * scale).toInt() and 1.inv()
        val metrics = DisplayMetrics().also {
            @Suppress("DEPRECATION")
            display.getRealMetrics(it)
        }
        // A display's size is its size, however many pixels the X screen gives it.
        val dpi = metrics.xdpi.takeIf { it in 20f..600f } ?: X_DPI.toFloat()
        val mmW = mm(w, dpi.toInt())
        val mmH = mm(h, dpi.toInt())
        val name = display.name.replace('\n', ' ').trim().ifEmpty { "Display $index" }
        return Output(index, sw, sh, mmW, mmH, (name.hashCode() * 31 + w) * 31 + h, name)
    }

    override fun close() {
        closed = true
        main.post { displays.unregisterDisplayListener(displayListener) }
        x?.close()
        x = null
    }

    companion object {
        private const val TAG = "VirtolaMonitors"
        /** Outputs the X server has: the phone and three more. */
        const val MAX_OUTPUTS = 4
        private const val MAX_LONG_SIDE = 1920
        /** The X server's own pixel density (XServer: -dpi 96). */
        private const val X_DPI = 96
        private const val CONNECT_TIMEOUT_MS = 60_000L

        private fun mm(pixels: Int, dpi: Int) = (pixels * 25.4f / dpi).toInt()

        /**
         * _VIRTOLA_LAYOUT: "<output> <x> <y> <width> <height>" per line; per
         * output its left, top, right and bottom.
         */
        fun parseLayout(text: String): Map<Int, List<Int>> = text.lineSequence().mapNotNull { line ->
            val f = line.trim().split(' ')
            val n = f.mapNotNull { it.toIntOrNull() }
            if (n.size != 5 || f.size != 5 || n[0] !in 0 until MAX_OUTPUTS || n[3] <= 0 || n[4] <= 0) null
            else n[0] to listOf(n[1], n[2], n[1] + n[3], n[2] + n[4])
        }.toMap()
    }
}
