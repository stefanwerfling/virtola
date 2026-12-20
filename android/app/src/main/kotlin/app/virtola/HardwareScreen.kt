package app.virtola

import android.hardware.HardwareBuffer
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The X screen of a machine in a hardware buffer, shared with the X server
 * (XServer, started with -ahb): the server draws BGRX pixels into it and
 * DesktopGl samples it as a texture, so nothing is copied per frame.
 * Native side: native/display/virtola-display.c.
 */
class HardwareScreen(val buffer: HardwareBuffer) {
    val width = buffer.width
    val height = buffer.height
    /** Pixels per line in the buffer (at least [width]). */
    val stride = stride(buffer)

    /** A copy of the pixels, [width] * 4 bytes per line; null if it cannot be read. */
    fun read(): ByteBuffer? {
        val pixels = lock(buffer) ?: return null
        try {
            val out = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.nativeOrder())
            if (stride == width) {
                out.put(pixels)
            } else {
                for (y in 0 until height) {
                    pixels.limit((y * stride + width) * 4).position(y * stride * 4)
                    out.put(pixels)
                }
            }
            return out.rewind() as ByteBuffer
        } finally {
            unlock(buffer)
        }
    }

    companion object {
        init {
            System.loadLibrary("virtola-display")
        }

        /** A unix socket listening at [path], or a negative errno. */
        @JvmStatic external fun listen(path: String): Int

        /** The buffer sent to socket [fd] within [timeoutMs], or null. */
        @JvmStatic external fun accept(fd: Int, timeoutMs: Int): HardwareBuffer?

        @JvmStatic external fun close(fd: Int)

        @JvmStatic private external fun stride(buffer: HardwareBuffer): Int

        /**
         * Makes [buffer] the contents of GL_TEXTURE_2D [texture] in the
         * current context; returns the EGLImage for [destroyImage], or 0.
         */
        @JvmStatic external fun bindTexture(buffer: HardwareBuffer, texture: Int): Long

        @JvmStatic external fun destroyImage(image: Long)

        @JvmStatic private external fun lock(buffer: HardwareBuffer): ByteBuffer?

        @JvmStatic private external fun unlock(buffer: HardwareBuffer)
    }
}
