package app.virtola

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Build
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.Closeable
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Decodes video for machines on the phone's hardware decoder. Virtola's
 * VA-API driver in the machine (native/va/virtola-va.c) connects to a Unix
 * socket in the machine's /tmp for every video a program decodes and sends
 * the frames; this feeds them to Android's MediaCodec and sends the pictures
 * back as NV12. See virtola-va.c for the protocol.
 *
 * The program waits for each picture before it asks for the next frame, so
 * the decoder must hand out pictures right away: the low-latency variant is
 * used where there is one.
 */
object VideoBridge {
    private const val TAG = "VirtolaVideo"

    /** Relative to the root filesystem (SOCKET_PATH in virtola-va.c). */
    private const val SOCKET = "tmp/virtola-video.sock"
    private const val MAX_FRAME = 16 shl 20
    private const val MAX_SIZE = 4096
    private const val DEQUEUE_US = 20_000L

    private val MIME = mapOf("vp9" to MediaFormat.MIMETYPE_VIDEO_VP9, "av1" to MediaFormat.MIMETYPE_VIDEO_AV1)

    /** Serves decoding requests from the machine until the result is closed. */
    fun start(machineId: String, rootfs: File): Closeable {
        val file = File(rootfs, SOCKET)
        file.delete()
        val listener = LocalSocket(LocalSocket.SOCKET_STREAM)
        listener.bind(LocalSocketAddress(file.path, LocalSocketAddress.Namespace.FILESYSTEM))
        val server = LocalServerSocket(listener.fileDescriptor)
        val open = AtomicBoolean(true)
        Thread {
            while (open.get()) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                Thread { client.use { serve(it) } }.apply { name = "video-client"; isDaemon = true }.start()
            }
        }.apply { name = "video-$machineId"; isDaemon = true }.start()
        return Closeable {
            open.set(false)
            // Closing alone does not wake accept(); shutting the socket down does.
            runCatching { Os.shutdown(listener.fileDescriptor, OsConstants.SHUT_RDWR) }
            runCatching { listener.close() }
            file.delete()
        }
    }

    private fun serve(client: LocalSocket) {
        val input = DataInputStream(client.inputStream.buffered(1 shl 16))
        val out = client.outputStream
        val request = readLine(input)?.split(' ')
        val mime = request?.getOrNull(1)?.let { MIME[it] }
        val width = request?.getOrNull(2)?.toIntOrNull() ?: 0
        val height = request?.getOrNull(3)?.toIntOrNull() ?: 0
        if (request?.size != 4 || request[0] != "START" || mime == null ||
            width !in 1..MAX_SIZE || height !in 1..MAX_SIZE
        ) {
            out.write("ERR bad request\n".toByteArray())
            return
        }
        val codec = runCatching { openDecoder(mime, width, height) }.getOrElse {
            Log.w(TAG, "No decoder for $mime ${width}x$height", it)
            out.write("ERR ${it.message ?: "no decoder"}\n".toByteArray())
            return
        }
        Log.i(TAG, "Decoding $mime ${width}x$height with ${codec.name}")
        out.write("OK\n".toByteArray())
        val done = AtomicBoolean(false)
        val pictures = Thread { sendPictures(codec, out, done) }.apply {
            name = "video-out"
            isDaemon = true
            start()
        }
        try {
            feedFrames(codec, input, done)
        } catch (e: IOException) {
            // The machine closed the connection: the video is over.
        } catch (e: RuntimeException) {
            Log.w(TAG, "Decoding failed", e)
            sendError(out, e.message ?: "decoder failed")
        } finally {
            done.set(true)
            pictures.join(1000)
            runCatching { codec.stop() }
            codec.release()
        }
    }

    private fun openDecoder(mime: String, width: Int, height: Int): MediaCodec {
        val format = MediaFormat.createVideoFormat(mime, width, height)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        val decoders = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { info ->
            !info.isEncoder && info.supportedTypes.any { it.equals(mime, ignoreCase = true) } &&
                (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || info.isHardwareAccelerated)
        }
        // A decoder made for low latency first: it does not hold pictures back.
        val name = (decoders.firstOrNull { it.name.endsWith(".low_latency") } ?: decoders.firstOrNull())?.name
            ?: throw IllegalStateException("no hardware decoder for $mime")
        val codec = MediaCodec.createByCodecName(name)
        try {
            codec.configure(format, null, null, 0)
            codec.start()
        } catch (e: RuntimeException) {
            codec.release()
            throw e
        }
        return codec
    }

    /** Reads "VFRM" frames from the machine into the decoder until it closes. */
    private fun feedFrames(codec: MediaCodec, input: DataInputStream, done: AtomicBoolean) {
        val head = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
        val chunk = ByteArray(1 shl 16)
        while (!done.get()) {
            head.clear()
            input.readFully(head.array())
            if (head.getInt(0) != MAGIC_FRAME) throw IOException("bad frame header")
            val seq = head.getInt(4).toLong() and 0xffffffffL
            val size = head.getInt(12)
            if (size !in 0..MAX_FRAME) throw IOException("bad frame size $size")
            var index: Int
            do index = codec.dequeueInputBuffer(DEQUEUE_US) while (index < 0 && !done.get())
            if (index < 0) return
            val buffer = codec.getInputBuffer(index) ?: throw IllegalStateException("no input buffer")
            if (size > buffer.capacity()) throw IllegalStateException("frame of $size bytes too big")
            buffer.clear()
            var left = size
            while (left > 0) {
                val n = input.read(chunk, 0, minOf(left, chunk.size))
                if (n < 0) throw IOException("connection closed")
                buffer.put(chunk, 0, n)
                left -= n
            }
            // The sequence number travels as the time stamp; frames with
            // flags bit 0 clear give no picture.
            codec.queueInputBuffer(index, 0, size, seq, 0)
        }
    }

    /** Sends each decoded picture to the machine as NV12, in order. */
    private fun sendPictures(codec: MediaCodec, out: OutputStream, done: AtomicBoolean) {
        val info = MediaCodec.BufferInfo()
        var picture = ByteArray(0)
        val head = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
        try {
            while (!done.get()) {
                val index = codec.dequeueOutputBuffer(info, DEQUEUE_US)
                if (index < 0) continue
                try {
                    val image = codec.getOutputImage(index) ?: continue
                    image.use {
                        val crop = it.cropRect
                        // NV12 rows hold whole U-V pairs: an odd width gets one more column.
                        val width = (crop.width() + 1) and 1.inv()
                        val height = crop.height()
                        val size = width * height + width * ((height + 1) / 2)
                        if (picture.size < size) picture = ByteArray(size)
                        toNv12(it, crop.left, crop.top, width, height, picture)
                        head.clear()
                        head.putInt(MAGIC_PICTURE).putInt(info.presentationTimeUs.toInt())
                            .putInt(width).putInt(height).putInt(size)
                        synchronized(out) {
                            out.write(head.array())
                            out.write(picture, 0, size)
                        }
                    }
                } finally {
                    codec.releaseOutputBuffer(index, false)
                }
            }
        } catch (e: IOException) {
            // The machine closed the connection.
        } catch (e: RuntimeException) {
            if (!done.get()) {
                Log.w(TAG, "Decoding failed", e)
                sendError(out, e.message ?: "decoder failed")
            }
        }
    }

    /**
     * Copies [width] x [height] pixels at ([left], [top]) of a YUV 4:2:0
     * image into [dst] as NV12 with rows of [width] bytes ([width] is even).
     */
    private fun toNv12(image: android.media.Image, left: Int, top: Int, width: Int, height: Int, dst: ByteArray) {
        val (yPlane, uPlane, vPlane) = image.planes
        val y = yPlane.buffer
        for (row in 0 until height) {
            y.position((top + row) * yPlane.rowStride + left)
            y.get(dst, row * width, minOf(width, y.remaining()))
        }
        val u = uPlane.buffer
        val v = vPlane.buffer
        val pairs = width / 2
        var o = width * height
        // Hardware decoders give semi-planar U-first (NV12): the U plane's
        // bytes are the interleaved rows already.
        val nv12 = uPlane.pixelStride == 2 && vPlane.pixelStride == 2 && uPlane.rowStride == vPlane.rowStride
        for (row in 0 until (height + 1) / 2) {
            val uStart = (top / 2 + row) * uPlane.rowStride + (left / 2) * uPlane.pixelStride
            val vStart = (top / 2 + row) * vPlane.rowStride + (left / 2) * vPlane.pixelStride
            if (nv12 && uStart + width <= u.limit()) {
                u.position(uStart)
                u.get(dst, o, width)
                o += width
            } else {
                // Planar, or the U plane's last row ending one byte early.
                for (col in 0 until pairs) {
                    dst[o++] = u.get(uStart + col * uPlane.pixelStride)
                    dst[o++] = v.get(vStart + col * vPlane.pixelStride)
                }
            }
        }
    }

    private fun sendError(out: OutputStream, message: String) {
        val text = message.take(200).toByteArray()
        val head = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(MAGIC_ERROR).putInt(text.size)
        runCatching {
            synchronized(out) {
                out.write(head.array())
                out.write(text)
            }
        }
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (sb.length < 128) {
            val c = input.read()
            if (c < 0) return null
            if (c == '\n'.code) return sb.toString()
            sb.append(c.toChar())
        }
        return null
    }

    private fun magic(text: String) =
        ByteBuffer.wrap(text.toByteArray()).order(ByteOrder.LITTLE_ENDIAN).int

    private val MAGIC_FRAME = magic("VFRM")
    private val MAGIC_PICTURE = magic("VOUT")
    private val MAGIC_ERROR = magic("VERR")
}
