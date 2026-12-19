package app.virtola

import android.os.SystemClock
import android.util.Log

/**
 * Frame timing of the desktop's render thread, for finding out why the
 * picture stutters. Off unless enabled with
 *   adb shell setprop log.tag.VirtolaFrames DEBUG
 * (read when the desktop opens); then a summary goes to the log every few
 * seconds. It covers frames handed to EGL only: when the display actually
 * showed them is SurfaceFlinger's business (dumpsys SurfaceFlinger --latency).
 *
 * Not thread-safe except [damaged]: use it from the render thread.
 */
class FrameStats {
    val enabled = Log.isLoggable(TAG, Log.DEBUG)

    /** When the first change since the last frame was reported; 0 if none. */
    @Volatile private var firstDamageAt = 0L

    private val waits = Series() // first damage -> start of the frame
    private val syncs = Series() // damageSubtract's round trip
    private val uploads = Series()
    private val draws = Series()
    private val swaps = Series()
    private val totals = Series() // start of the frame -> swap returned
    private val intervals = Series() // start of a frame -> start of the next
    private var uploadedPixels = 0L
    private var frameStart = 0L
    private var lastFrameStart = 0L
    private var mark = 0L
    private var windowStart = 0L

    /** From any thread: the X server reported a change. */
    fun damaged() {
        if (enabled && firstDamageAt == 0L) firstDamageAt = SystemClock.elapsedRealtimeNanos()
    }

    fun frameStarted() {
        if (!enabled) return
        val now = SystemClock.elapsedRealtimeNanos()
        if (windowStart == 0L) windowStart = now
        val damage = firstDamageAt
        firstDamageAt = 0L
        if (damage != 0L) waits.add(now - damage)
        if (lastFrameStart != 0L) intervals.add(now - lastFrameStart)
        lastFrameStart = now
        frameStart = now
        mark = now
    }

    fun synced() = step(syncs)
    fun uploaded(pixels: Long) = step(uploads) { uploadedPixels += pixels }
    fun drawn() = step(draws)

    fun swapped() {
        if (!enabled) return
        step(swaps)
        totals.add(mark - frameStart)
        val elapsed = mark - windowStart
        if (elapsed >= REPORT_NS) {
            report(elapsed)
            windowStart = mark
        }
    }

    private inline fun step(series: Series, also: () -> Unit = {}) {
        if (!enabled) return
        val now = SystemClock.elapsedRealtimeNanos()
        series.add(now - mark)
        mark = now
        also()
    }

    private fun report(elapsed: Long) {
        val frames = totals.count
        Log.d(
            TAG,
            "%d frames in %.2f s = %.1f/s to EGL, %.1f Mpx/s uploaded | interval %s | damage->frame %s | sync %s | upload %s | draw %s | swap %s | total %s"
                .format(
                    frames, elapsed / 1e9, frames * 1e9 / elapsed, uploadedPixels * 1e3 / elapsed,
                    intervals, waits, syncs, uploads, draws, swaps, totals,
                ),
        )
        for (s in listOf(waits, syncs, uploads, draws, swaps, totals, intervals)) s.clear()
        uploadedPixels = 0
    }

    /** Durations of one kind in a reporting window (nanoseconds). */
    private class Series {
        private var values = LongArray(256)
        var count = 0
            private set

        fun add(ns: Long) {
            if (count == values.size) values = values.copyOf(count * 2)
            values[count++] = ns
        }

        fun clear() {
            count = 0
        }

        /** p50/p95/p99/max in milliseconds. */
        override fun toString(): String {
            if (count == 0) return "-"
            val sorted = values.copyOf(count).also { it.sort() }
            fun p(q: Double) = sorted[((count - 1) * q).toInt()] / 1e6
            return "%.1f/%.1f/%.1f/%.1f".format(p(0.5), p(0.95), p(0.99), sorted[count - 1] / 1e6)
        }
    }

    private companion object {
        const val TAG = "VirtolaFrames"
        const val REPORT_NS = 5_000_000_000L
    }
}
