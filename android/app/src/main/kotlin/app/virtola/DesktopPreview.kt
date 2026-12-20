package app.virtola

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Rect
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * Small pictures of machines' desktops for the machine list, taken from the
 * Xvfb framebuffer file. The last one is kept next to the machine, so a
 * stopped machine still shows what was on its screen.
 */
object DesktopPreview {
    /** Width of a preview; enough for a sharp card on a tablet. */
    private const val WIDTH = 480
    private const val QUALITY = 80
    private const val FILE = "preview.jpg"

    /** Last saved preview of a machine. */
    fun saved(machineDir: File) = File(machineDir, FILE)

    /**
     * Takes a preview from [framebuffer] and saves it in [machineDir];
     * null if the framebuffer is not there (yet) or has an unknown format.
     */
    fun capture(framebuffer: File, machineDir: File): ByteArray? =
        readFramebuffer(framebuffer)?.let { save(it, machineDir) }

    /** The same from a screen in a hardware buffer. */
    fun capture(screen: HardwareScreen, machineDir: File): ByteArray? {
        val pixels = screen.read() ?: return null
        val full = Bitmap.createBitmap(screen.width, screen.height, Bitmap.Config.ARGB_8888).apply {
            copyPixelsFromBuffer(pixels)
            setHasAlpha(false)
        }
        return save(full, machineDir)
    }

    private fun save(full: Bitmap, machineDir: File): ByteArray? {
        val small = shrink(full)
        val jpeg = ByteArrayOutputStream().also { small.compress(Bitmap.CompressFormat.JPEG, QUALITY, it) }
            .toByteArray()
        small.recycle()
        val target = saved(machineDir)
        val tmp = File(machineDir, "$FILE.tmp")
        runCatching {
            tmp.writeBytes(jpeg)
            tmp.renameTo(target)
        }
        return jpeg
    }

    /** XWD file: big-endian header, then BGRX pixels (as DesktopActivity reads it). */
    private fun readFramebuffer(file: File): Bitmap? = runCatching {
        if (!file.exists()) return null
        RandomAccessFile(file, "r").use { raf ->
            val map = raf.channel.map(FileChannel.MapMode.READ_ONLY, 0, raf.length())
            val h = map.duplicate().order(ByteOrder.BIG_ENDIAN)
            val headerSize = h.getInt(0)
            val width = h.getInt(4 * 4)
            val height = h.getInt(5 * 4)
            val bitsPerPixel = h.getInt(11 * 4)
            val bytesPerLine = h.getInt(12 * 4)
            val colors = h.getInt(19 * 4)
            val offset = headerSize + colors * 12
            if (bitsPerPixel != 32 || bytesPerLine != width * 4 || width <= 0 || height <= 0) return null
            if (offset + bytesPerLine.toLong() * height > raf.length()) return null
            val pixels = map.duplicate().apply {
                position(offset)
                limit(offset + bytesPerLine * height)
            }.slice()
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
                copyPixelsFromBuffer(pixels)
                // The X byte is not alpha: keep scaling from treating it as such.
                setHasAlpha(false)
            }
        }
    }.getOrNull()

    /**
     * Halves the picture until it is close to [WIDTH], so text and edges are
     * averaged rather than dropped, then draws it at [WIDTH] with red and
     * blue swapped (BGRX) and made opaque.
     */
    private fun shrink(full: Bitmap): Bitmap {
        var b = full
        while (b.width >= WIDTH * 2) {
            val half = Bitmap.createScaledBitmap(b, b.width / 2, b.height / 2, true)
            if (b !== half) b.recycle()
            b = half
        }
        val height = (WIDTH.toLong() * b.height / b.width).toInt().coerceAtLeast(1)
        val out = Bitmap.createBitmap(WIDTH, height, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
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
        Canvas(out).drawBitmap(b, null, Rect(0, 0, WIDTH, height), paint)
        b.recycle()
        return out
    }
}
