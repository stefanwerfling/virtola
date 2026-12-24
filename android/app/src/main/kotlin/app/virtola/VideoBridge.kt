package app.virtola

import android.content.Context
import android.graphics.ImageFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Decodes video for machines on the phone's hardware decoder. Virtola's
 * VA-API driver in the machine (native/va/virtola-va.c) connects to a Unix
 * socket in the machine's /tmp for every video a program decodes and sends
 * the frames; this feeds them to Android's MediaCodec and writes the
 * pictures into the driver's surfaces, dma-bufs it shares (as NV12, through
 * libvirtola-video.so; sent back over the socket where a surface cannot be
 * mapped). Pictures are 8-bit NV12, or 10-bit P010 (16-bit samples) for
 * 10-bit video. See virtola-va.c for the protocol.
 *
 * The program waits for each picture before it asks for the next frame, so
 * the decoder must hand out pictures right away: the low-latency variant is
 * used where there is one.
 *
 * While frames come in, the phone is kept from sleeping (see [Awake]).
 */
object VideoBridge {
    private const val TAG = "VirtolaVideo"

    /** Relative to the root filesystem (SOCKET_PATH in virtola-va.c). */
    private const val SOCKET = "tmp/virtola-video.sock"
    private const val MAX_FRAME = 16 shl 20
    private const val MAX_SIZE = 4096
    private const val DEQUEUE_US = 20_000L

    /** How long the phone stays awake after the last frame. */
    private const val AWAKE_MS = 5_000L
    /** How often a running video renews that. */
    private const val AWAKE_RENEW_MS = 1_000L

    init {
        System.loadLibrary("virtola-video")
    }

    @JvmStatic private external fun map(fd: Int, size: Long): Long

    @JvmStatic private external fun unmap(address: Long, size: Long)

    @JvmStatic private external fun copyPicture(
        fd: Int, address: Long, stride: Int, uvOffset: Int, surfaceWidth: Int, surfaceHeight: Int,
        y: ByteBuffer, yStride: Int, u: ByteBuffer, v: ByteBuffer, uvStride: Int, uvPixelStride: Int,
        left: Int, top: Int, width: Int, height: Int, bytes: Int,
    ): Boolean

    /** A surface of the driver, mapped (address 0 if it could not be). */
    private class Surface(
        val file: ParcelFileDescriptor, val address: Long, val size: Long,
        val width: Int, val height: Int, val stride: Int, val uvOffset: Int,
    )

    /** What one connection knows: the surfaces, and the surface of each frame. */
    private class Session {
        val surfaces = ConcurrentHashMap<Int, Surface>()
        val targets = ConcurrentHashMap<Long, Int>()
        /** Surfaces replaced while a picture may still be written into them. */
        val retired = mutableListOf<Surface>()

        fun close() {
            for (s in surfaces.values + retired) {
                if (s.address != 0L) unmap(s.address, s.size)
                runCatching { s.file.close() }
            }
            surfaces.clear()
            retired.clear()
        }
    }

    /**
     * Keeps the CPU running while one video plays. With the screen off and
     * no charger the phone suspends whenever nothing holds a wake lock; a
     * foreground service does not prevent that. Every suspend freezes the
     * whole app and machine for about a second, so the pictures come late
     * and Firefox, after a few late ones, gives up on the hardware decoder
     * and decodes in software on the little cores it gets while the phone is
     * locked. The lock times out on its own when frames stop
     * coming (a paused video keeps its connection), so it is renewed now and
     * then, not taken for the whole connection.
     */
    private class Awake(context: Context) {
        private val lock = context.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Virtola:video")
            .apply { setReferenceCounted(false) }
        private var renewed = 0L

        fun frame() {
            val now = SystemClock.elapsedRealtime()
            if (renewed != 0L && now - renewed < AWAKE_RENEW_MS) return
            renewed = now
            lock.acquire(AWAKE_MS)
        }

        fun release() {
            runCatching { if (lock.isHeld) lock.release() }
        }
    }

    /** The profile of 10-bit video for each type that has one here. */
    private val TEN_BIT_PROFILE = mapOf(
        MediaFormat.MIMETYPE_VIDEO_VP9 to MediaCodecInfo.CodecProfileLevel.VP9Profile2,
        MediaFormat.MIMETYPE_VIDEO_AV1 to MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10,
        MediaFormat.MIMETYPE_VIDEO_HEVC to MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10,
    )

    private val MIME = mapOf(
        "vp9" to MediaFormat.MIMETYPE_VIDEO_VP9,
        "av1" to MediaFormat.MIMETYPE_VIDEO_AV1,
        "h264" to MediaFormat.MIMETYPE_VIDEO_AVC,
        "hevc" to MediaFormat.MIMETYPE_VIDEO_HEVC,
    )

    /** Serves decoding requests from the machine until the result is closed. */
    fun start(context: Context, machineId: String, rootfs: File): Closeable {
        val app = context.applicationContext
        val file = File(rootfs, SOCKET)
        file.delete()
        val listener = LocalSocket(LocalSocket.SOCKET_STREAM)
        listener.bind(LocalSocketAddress(file.path, LocalSocketAddress.Namespace.FILESYSTEM))
        val server = LocalServerSocket(listener.fileDescriptor)
        val open = AtomicBoolean(true)
        Thread {
            while (open.get()) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                Thread { client.use { serve(app, it) } }.apply { name = "video-client"; isDaemon = true }.start()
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

    private fun serve(context: Context, client: LocalSocket) {
        // Unbuffered: a surface's dma-buf comes with the read that takes
        // its message, and reading ahead would mix them up.
        val input = DataInputStream(client.inputStream)
        val out = client.outputStream
        val request = readLine(input)?.split(' ')
        val mime = request?.getOrNull(1)?.let { MIME[it] }
        val width = request?.getOrNull(2)?.toIntOrNull() ?: 0
        val height = request?.getOrNull(3)?.toIntOrNull() ?: 0
        // Bits per sample; drivers before 10-bit video send none.
        val bits = request?.getOrNull(4)?.toIntOrNull() ?: 8
        if (request == null || request.size !in 4..5 || request[0] != "START" || mime == null ||
            width !in 1..MAX_SIZE || height !in 1..MAX_SIZE || bits !in setOf(8, 10)
        ) {
            out.write("ERR bad request\n".toByteArray())
            return
        }
        val codec = runCatching { openDecoder(mime, width, height, bits) }.getOrElse {
            Log.w(TAG, "No decoder for $mime ${width}x$height ($bits bits)", it)
            out.write("ERR ${it.message ?: "no decoder"}\n".toByteArray())
            return
        }
        Log.i(TAG, "Decoding $mime ${width}x$height ($bits bits) with ${codec.name}")
        // Qualcomm's decoders (tested: S23) decode interlaced H.264 into one
        // field shown twice; the driver then refuses such video, and the
        // program decodes it in software.
        out.write(if (codec.name.startsWith("c2.qti.")) "OK progressive\n".toByteArray() else "OK\n".toByteArray())
        val done = AtomicBoolean(false)
        val session = Session()
        val awake = Awake(context)
        val bytes = if (bits == 10) 2 else 1
        val pictures = Thread { sendPictures(codec, session, out, done, bytes) }.apply {
            name = "video-out"
            isDaemon = true
            start()
        }
        try {
            feedFrames(codec, client, input, session, awake, done)
        } catch (e: IOException) {
            // The machine closed the connection: the video is over.
        } catch (e: RuntimeException) {
            Log.w(TAG, "Decoding failed", e)
            sendError(out, e.message ?: "decoder failed")
        } finally {
            done.set(true)
            awake.release()
            pictures.join(1000)
            runCatching { codec.stop() }
            codec.release()
            if (!pictures.isAlive) session.close() // else leaked rather than unmapped under it
        }
    }

    private fun openDecoder(mime: String, width: Int, height: Int, bits: Int): MediaCodec {
        val format = MediaFormat.createVideoFormat(mime, width, height)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        val p010 = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010
        if (bits == 10) {
            // 10-bit pictures as P010, and the profile that has them.
            if (Build.VERSION.SDK_INT < 33) throw IllegalStateException("10-bit video needs Android 13")
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, p010)
            TEN_BIT_PROFILE[mime]?.let { format.setInteger(MediaFormat.KEY_PROFILE, it) }
        }
        val decoders = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { info ->
            if (info.isEncoder || info.supportedTypes.none { it.equals(mime, ignoreCase = true) }) return@filter false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !info.isHardwareAccelerated) return@filter false
            val caps = runCatching { info.getCapabilitiesForType(mime) }.getOrNull() ?: return@filter false
            // The size checked here: Qualcomm's decoders (minimum 96x96)
            // take smaller video at configure and fail on the first frame.
            caps.videoCapabilities?.isSizeSupported(width, height) != false && (bits == 8 || p010 in caps.colorFormats)
        }
        // A decoder made for low latency first: it does not hold pictures back.
        val name = (decoders.firstOrNull { it.name.endsWith(".low_latency") } ?: decoders.firstOrNull())?.name
            ?: throw IllegalStateException("no hardware decoder for $mime ${width}x$height ($bits bits)")
        val codec = MediaCodec.createByCodecName(name)
        // Qualcomm's decoders hold H.264 and HEVC pictures back for display
        // order (whatever the stream says about reordering); the program
        // waits for each, so they are wanted in decoding order. Others
        // ignore the key.
        format.setInteger("vendor.qti-ext-dec-picture-order.enable", 1)
        try {
            codec.configure(format, null, null, 0)
            codec.start()
        } catch (e: RuntimeException) {
            codec.release()
            throw e
        }
        return codec
    }

    /** Takes a surface the driver shares ("VSRF", the head's first 4 bytes read). */
    private fun addSurface(client: LocalSocket, input: DataInputStream, session: Session) {
        val head = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
        input.readFully(head.array())
        val fd = client.ancillaryFileDescriptors?.singleOrNull() ?: throw IOException("surface without dma-buf")
        val file = ParcelFileDescriptor.dup(fd)
        runCatching { Os.close(fd) }
        val id = head.getInt(0)
        val size = head.getInt(20).toLong() and 0xffffffffL
        val surface = Surface(
            file, map(file.fd, size), size,
            width = head.getInt(4), height = head.getInt(8), stride = head.getInt(12), uvOffset = head.getInt(16),
        )
        if (surface.address == 0L) Log.w(TAG, "Cannot map surface ${Integer.toHexString(id)}")
        session.surfaces.put(id, surface)?.let { synchronized(session.retired) { session.retired += it } }
    }

    /** Reads frames from the machine into the decoder until it closes. */
    private fun feedFrames(
        codec: MediaCodec, client: LocalSocket, input: DataInputStream, session: Session, awake: Awake,
        done: AtomicBoolean,
    ) {
        val head = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
        val chunk = ByteArray(1 shl 16)
        while (!done.get()) {
            head.clear()
            input.readFully(head.array(), 0, 4)
            if (head.getInt(0) == MAGIC_SURFACE) {
                addSurface(client, input, session)
                continue
            }
            input.readFully(head.array(), 4, 16)
            if (head.getInt(0) != MAGIC_FRAME) throw IOException("bad frame header")
            awake.frame()
            val seq = head.getInt(4).toLong() and 0xffffffffL
            val size = head.getInt(12)
            if (head.getInt(8) and 1 != 0) session.targets[seq] = head.getInt(16)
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

    /** Hands each decoded picture to the machine, in order. */
    private fun sendPictures(codec: MediaCodec, session: Session, out: OutputStream, done: AtomicBoolean, bytes: Int) {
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
                        // A 10-bit picture where 8 bits are wanted, or the other way round.
                        val ten = Build.VERSION.SDK_INT >= 33 && it.format == ImageFormat.YCBCR_P010
                        if (ten != (bytes == 2)) throw IllegalStateException("picture of ${if (ten) 10 else 8} bits")
                        val crop = it.cropRect
                        // NV12 rows hold whole U-V pairs: an odd width gets one more column.
                        val width = (crop.width() + 1) and 1.inv()
                        val height = crop.height()
                        val seq = info.presentationTimeUs
                        val surface = session.targets.remove(seq)?.let { id -> session.surfaces[id] }
                        if (surface != null && surface.address != 0L) {
                            val (y, u, v) = it.planes
                            if (copyPicture(
                                    surface.file.fd, surface.address, surface.stride, surface.uvOffset,
                                    surface.width, surface.height, y.buffer, y.rowStride, u.buffer, v.buffer,
                                    u.rowStride, u.pixelStride, crop.left, crop.top, width, height, bytes,
                                )
                            ) {
                                head.clear()
                                head.putInt(MAGIC_WRITTEN).putInt(seq.toInt()).putInt(width).putInt(height)
                                synchronized(out) { out.write(head.array(), 0, 16) }
                                return@use
                            }
                        }
                        val size = (width * height + width * ((height + 1) / 2)) * bytes
                        if (picture.size < size) picture = ByteArray(size)
                        toNv12(it, crop.left, crop.top, width, height, bytes, picture)
                        head.clear()
                        head.putInt(MAGIC_PICTURE).putInt(seq.toInt())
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
     * image into [dst] as NV12 (P010 with [bytes] 2) with rows of [width]
     * samples ([width] is even).
     */
    private fun toNv12(
        image: android.media.Image, left: Int, top: Int, width: Int, height: Int, bytes: Int, dst: ByteArray,
    ) {
        val (yPlane, uPlane, vPlane) = image.planes
        val y = yPlane.buffer
        val row = width * bytes
        for (r in 0 until height) {
            y.position((top + r) * yPlane.rowStride + left * bytes)
            y.get(dst, r * row, minOf(row, y.remaining()))
        }
        val u = uPlane.buffer
        val v = vPlane.buffer
        val pairs = width / 2
        var o = row * height
        // Hardware decoders give semi-planar U-first (NV12, P010): the U
        // plane's bytes are the interleaved rows already.
        val semiPlanar = uPlane.pixelStride == 2 * bytes && vPlane.pixelStride == 2 * bytes &&
            uPlane.rowStride == vPlane.rowStride
        for (r in 0 until (height + 1) / 2) {
            val uStart = (top / 2 + r) * uPlane.rowStride + (left / 2) * uPlane.pixelStride
            val vStart = (top / 2 + r) * vPlane.rowStride + (left / 2) * vPlane.pixelStride
            if (semiPlanar && uStart + row <= u.limit()) {
                u.position(uStart)
                u.get(dst, o, row)
                o += row
            } else {
                // Planar, or the U plane's last row ending a sample early.
                for (col in 0 until pairs) {
                    for (b in 0 until bytes) dst[o++] = u.get(uStart + col * uPlane.pixelStride + b)
                    for (b in 0 until bytes) dst[o++] = v.get(vStart + col * vPlane.pixelStride + b)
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

    private val MAGIC_SURFACE = magic("VSRF")
    private val MAGIC_FRAME = magic("VFRM")
    private val MAGIC_WRITTEN = magic("VPIC")
    private val MAGIC_PICTURE = magic("VOUT")
    private val MAGIC_ERROR = magic("VERR")
}
