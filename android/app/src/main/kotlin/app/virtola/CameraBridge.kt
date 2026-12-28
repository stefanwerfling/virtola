package app.virtola

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.display.DisplayManager
import android.media.Image
import android.media.ImageReader
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Handler
import android.os.HandlerThread
import android.system.Os
import android.system.OsConstants
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Display
import android.view.Surface
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONArray
import org.json.JSONObject

/**
 * Lends the phone's cameras to a machine. libvirtola-camera.so in the machine
 * emulates /dev/video0 (front) and /dev/video1 (back); when a program starts
 * streaming, it connects to a Unix socket in the machine's /tmp and asks for
 * "START <front|back> <width> <height> <fps>". This answers "OK" and then
 * sends frames (a 4-byte header whose first byte is the clockwise quarter
 * turns that make the picture upright, then I420), or "ERR <reason>". The
 * camera is on exactly as long as the connection lasts.
 */
object CameraBridge : MachineServiceType {
    override val id = "camera"
    override val permission = Manifest.permission.CAMERA
    override val foregroundType = android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA

    override fun open(machine: MachineServiceContext): MachineService = object : MachineService {
        private var server: Closeable? = null

        override fun started() {
            val part = machine.report.part(id)
            part.change {
                backend = "camera2"
                val cameras = runCatching { cameras(machine.context) }.getOrElse { JSONArray() }
                measured.put("cameras", cameras)
                measured.put("permission", hasPermission(machine.context))
                fallback = if (cameras.length() == 0) "no front or back camera" else null
                listOf("sessions", "refused", "failed", "frames").forEach { runtime.put(it, 0) }
                runtime.put("recent", JSONArray())
            }
            server = start(machine.context, machine.id, machine.rootfs, part)
        }

        override fun close() {
            server?.close()
        }
    }

    private const val TAG = "VirtolaCamera"

    /** Relative to the root filesystem (see virtola-camera.c). */
    private const val SOCKET = "tmp/virtola-camera.sock"
    private const val HEADER_BYTES = 4
    private const val PERMISSION_WAIT_MS = 25_000L
    private const val OPEN_TIMEOUT_MS = 10_000L
    /** START_TIMEOUT_MS in virtola-camera.c. */
    private const val GUEST_WAIT_MS = 30_000L

    private fun hasPermission(context: Context) = MachineServices.hasPermission(context, permission)

    /** The cameras the machine gets (/dev/video0 front, /dev/video1 back) and what they deliver. */
    private fun cameras(context: Context): JSONArray {
        val manager = context.getSystemService(CameraManager::class.java)
        val list = JSONArray()
        for ((facing, name) in listOf(
            CameraCharacteristics.LENS_FACING_FRONT to "front",
            CameraCharacteristics.LENS_FACING_BACK to "back",
        )) {
            val id = manager.cameraIdList.firstOrNull {
                manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == facing
            } ?: continue
            val chars = manager.getCameraCharacteristics(id)
            val sizes = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?.getOutputSizes(ImageFormat.YUV_420_888).orEmpty()
                .sortedByDescending { it.width * it.height }
            val rates = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                .orEmpty().map { it.upper }.distinct().sorted()
            list.put(
                JSONObject()
                    .put("facing", name)
                    .put("device", if (name == "front") "/dev/video0" else "/dev/video1")
                    .put("sensor_orientation", chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0)
                    .put("sizes", JSONArray(sizes.map { "${it.width}x${it.height}" }))
                    .put("fps", JSONArray(rates)),
            )
        }
        return list
    }

    /** Serves camera requests from the machine until the result is closed. */
    fun start(context: Context, machineId: String, rootfs: File, part: HardwareReport.Part): Closeable {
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
                Thread { serve(app, client, part) }.apply { name = "camera-client"; isDaemon = true }.start()
            }
        }.apply { name = "camera-$machineId"; isDaemon = true }.start()
        return Closeable {
            open.set(false)
            // Closing alone does not wake accept(); shutting the socket down does.
            runCatching { Os.shutdown(listener.fileDescriptor, OsConstants.SHUT_RDWR) }
            runCatching { listener.close() }
            file.delete()
        }
    }

    private fun serve(context: Context, client: LocalSocket, part: HardwareReport.Part) {
        // What became of the request, for the report.
        val session = Session()
        // The machine may hang up at any point (a program giving up while
        // the user is asked for the camera); that must not end the app.
        runCatching { client.use { serveRequest(context, it, session) } }
            .onFailure {
                Log.d(TAG, "Camera client ended: ${it.message}")
                if (session.result == null) session.result = "hung up"
            }
        session.report(part)
    }

    /** One request from the machine, as the report shows it. */
    private class Session {
        var facing = ""
        var size = ""
        var fps = 0
        /** "streamed", "refused" (permission), "failed" or "hung up"; null while open. */
        var result: String? = null
        var reason: String? = null
        val frames = AtomicLong()
        private val begun = System.currentTimeMillis()

        fun report(part: HardwareReport.Part) = part.change {
            when (result) {
                "streamed" -> count("sessions")
                "refused" -> count("refused")
                "failed", "bad request" -> count("failed")
            }
            count("frames", frames.get())
            recent(
                JSONObject()
                    .put("facing", facing).put("size", size).put("fps", fps)
                    .put("result", result ?: "ended")
                    .put("reason", reason ?: JSONObject.NULL)
                    .put("frames", frames.get())
                    .put("seconds", (System.currentTimeMillis() - begun) / 1000),
            )
        }
    }

    private fun serveRequest(context: Context, client: LocalSocket, session: Session) {
        val input = client.inputStream
        val out = client.outputStream
        val requested = System.currentTimeMillis()
        val request = readLine(input)?.split(' ')
        if (request == null || request.size != 5 || request[0] != "START") {
            session.result = "bad request"
            out.write("ERR bad request\n".toByteArray())
            return
        }
        val facing = if (request[1] == "back") {
            CameraCharacteristics.LENS_FACING_BACK
        } else {
            CameraCharacteristics.LENS_FACING_FRONT
        }
        val width = request[2].toIntOrNull() ?: 0
        val height = request[3].toIntOrNull() ?: 0
        val fps = request[4].toIntOrNull() ?: 30
        session.facing = request[1]
        session.size = "${width}x$height"
        session.fps = fps

        if (!awaitPermission(context)) {
            session.result = "refused"
            out.write("ERR Virtola may not use the camera\n".toByteArray())
            return
        }
        val stream = runCatching { CameraStream.open(context, facing, width, height, fps, out, session.frames) {
            // The camera failed: the machine must hear of it, not wait for frames
            // forever. Ends the read below; closing the connection tells it.
            runCatching { client.shutdownInput() }
        } }
            .getOrElse {
                Log.w(TAG, "Cannot start camera", it)
                session.result = "failed"
                session.reason = it.message ?: "camera unavailable"
                out.write("ERR ${it.message ?: "camera unavailable"}\n".toByteArray())
                return
            }
        stream.use {
            // "OK" goes out once the camera is open (see start); a camera
            // that does not open in time is reported as an error.
            // The machine waits GUEST_WAIT_MS for the answer, asking for
            // permission included; opening gets what is left of that.
            val left = GUEST_WAIT_MS - 1000 - (System.currentTimeMillis() - requested)
            stream.start(left.coerceIn(1000, OPEN_TIMEOUT_MS))?.let { problem ->
                session.result = "failed"
                session.reason = problem
                out.write("ERR $problem\n".toByteArray())
                return
            }
            session.result = "streamed"
            // The machine ends streaming by closing the connection.
            val buf = ByteArray(64)
            try {
                while (input.read(buf) >= 0 && !stream.failed) Unit
            } catch (_: java.io.IOException) {
                // Connection closed.
            }
            stream.why?.let {
                session.result = "failed"
                session.reason = it
            }
        }
    }

    private fun awaitPermission(context: Context): Boolean {
        if (hasPermission(context)) return true
        MachineServices.askFor?.invoke(Manifest.permission.CAMERA)
        val end = System.currentTimeMillis() + PERMISSION_WAIT_MS
        while (System.currentTimeMillis() < end) {
            Thread.sleep(250)
            if (hasPermission(context)) {
                ContainerService.allowDevices(context)
                return true
            }
        }
        return false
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

    /**
     * One open camera sending I420 frames of [width] x [height] to [out].
     * Made by [open], which checks the request before anything is set up.
     */
    @SuppressLint("MissingPermission") // checked by awaitPermission
    private class CameraStream private constructor(
        private val context: Context,
        private val cameraId: String,
        private val sensorOrientation: Int,
        private val isFront: Boolean,
        private val width: Int,
        private val height: Int,
        private val fpsRange: Range<Int>?,
        private val out: OutputStream,
        private val frames: AtomicLong,
        /** Called once when the camera fails while streaming (on any thread). */
        private val onFailed: () -> Unit,
    ) : Closeable {
        private val manager = context.getSystemService(CameraManager::class.java)
        private val thread = HandlerThread("camera-frames").apply { start() }
        private val handler = Handler(thread.looper)
        private val executor = Executor { handler.post(it) }
        private val reader: ImageReader
        private val frame: ByteArray
        private var device: CameraDevice? = null
        private var session: CameraCaptureSession? = null
        @Volatile var failed = false
            private set
        /** Why it [failed], for the report. */
        @Volatile var why: String? = null
            private set
        @Volatile private var lastFrameAt = 0L

        /** Marks the stream failed; the first time, tells [onFailed]. */
        private fun fail(reason: String) {
            synchronized(this) {
                if (failed) return
                failed = true
                why = reason
            }
            Log.w(TAG, "Camera $cameraId: $reason")
            onFailed()
        }

        /** The machine closed the connection: the normal end, not a failure of the camera. */
        private fun machineGone() {
            failed = true
        }

        /** Fails the stream when frames stop coming (a camera that went quiet). */
        private val watchdog = object : Runnable {
            override fun run() {
                if (failed) return
                if (android.os.SystemClock.uptimeMillis() - lastFrameAt > FRAME_STALL_MS) {
                    fail(if (frames.get() == 0L) "no frame from the camera" else "the camera stopped sending frames")
                } else {
                    handler.postDelayed(this, FRAME_STALL_MS / 4)
                }
            }
        }

        init {
            try {
                reader = ImageReader.newInstance(width, height, ImageFormat.YUV_420_888, 3)
                frame = ByteArray(HEADER_BYTES + width * height * 3 / 2)
            } catch (e: Throwable) {
                thread.quitSafely()
                throw e
            }
        }

        companion object {
            /** Time without a frame after which the camera counts as failed. */
            private const val FRAME_STALL_MS = 10_000L
            /** Most pixels a frame may have: 4K. */
            private const val MAX_PIXELS = 3840 * 2160

            /**
             * The camera facing [facing] at a size it delivers; throws, with
             * nothing set up, for a request it cannot take.
             */
            fun open(
                context: Context, facing: Int, width: Int, height: Int, fps: Int,
                out: OutputStream, frames: AtomicLong, onFailed: () -> Unit,
            ): CameraStream {
                if (width <= 0 || height <= 0 || width.toLong() * height > MAX_PIXELS || (width or height) and 1 != 0) {
                    throw IllegalStateException("camera cannot deliver ${width}x$height")
                }
                val manager = context.getSystemService(CameraManager::class.java)
                val cameraId = manager.cameraIdList.firstOrNull {
                    manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == facing
                } ?: throw IllegalStateException("no such camera")
                val chars = manager.getCameraCharacteristics(cameraId)
                val sizes = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    ?.getOutputSizes(ImageFormat.YUV_420_888).orEmpty()
                if (Size(width, height) !in sizes) throw IllegalStateException("camera cannot deliver ${width}x$height")
                // Prefer a range ending at the wanted rate that may drop lower in the dark.
                val fpsRange = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                    ?.filter { it.upper == fps }?.minByOrNull { it.lower }
                return CameraStream(
                    context, cameraId, chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0,
                    facing == CameraCharacteristics.LENS_FACING_FRONT, width, height, fpsRange, out, frames, onFailed,
                )
            }
        }

        /** Set when start() stopped waiting; a camera opening later is closed again. */
        private var gaveUp = false
        private val openLock = Any()

        /**
         * Opens the camera and starts streaming; sends "OK" before the first
         * frame. Returns null on success, else why the camera did not open.
         */
        fun start(timeoutMs: Long): String? {
            val opened = CountDownLatch(1)
            reader.setOnImageAvailableListener({ r ->
                r.acquireLatestImage()?.use(::send)
            }, handler)
            manager.openCamera(cameraId, executor, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    synchronized(openLock) {
                        if (gaveUp) {
                            camera.close()
                            return
                        }
                        device = camera
                        // On this thread, so it is written before any frame.
                        runCatching { out.write("OK\n".toByteArray()) }.onFailure { machineGone() }
                    }
                    if (!failed) {
                        runCatching { configure(camera) }.onFailure { fail("cannot set up the camera: ${it.message}") }
                        lastFrameAt = android.os.SystemClock.uptimeMillis()
                        handler.postDelayed(watchdog, FRAME_STALL_MS / 4)
                    }
                    opened.countDown()
                }

                override fun onDisconnected(camera: CameraDevice) {
                    fail("another app took the camera")
                    camera.close()
                    opened.countDown()
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    fail("camera error $error")
                    camera.close()
                    opened.countDown()
                }
            })
            val inTime = opened.await(timeoutMs, TimeUnit.MILLISECONDS)
            synchronized(openLock) {
                if (!inTime && device == null) {
                    gaveUp = true
                    synchronized(this) { failed = true }
                    Log.w(TAG, "Camera $cameraId did not open within $timeoutMs ms")
                    return "the camera did not open in time (in use by another app?)"
                }
            }
            return if (device == null) "the camera could not be opened" else null
        }

        private fun configure(camera: CameraDevice) {
            val config = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                listOf(OutputConfiguration(reader.surface)),
                executor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        session = s
                        // The camera may be gone again already: that throws.
                        runCatching {
                            val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                                addTarget(reader.surface)
                                fpsRange?.let { set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
                            }
                            s.setRepeatingRequest(request.build(), null, handler)
                        }.onFailure { fail("cannot start the camera: ${it.message}") }
                    }

                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        fail("the camera refused the stream")
                    }
                },
            )
            camera.createCaptureSession(config)
        }

        /** Clockwise quarter turns (0-3) that make the picture upright. */
        private fun quarterTurns(): Int {
            val rotation = when (context.getSystemService(DisplayManager::class.java)
                .getDisplay(Display.DEFAULT_DISPLAY)?.rotation) {
                Surface.ROTATION_90 -> 90
                Surface.ROTATION_180 -> 180
                Surface.ROTATION_270 -> 270
                else -> 0
            }
            val turn = if (isFront) (sensorOrientation + rotation) % 360 else (sensorOrientation - rotation + 360) % 360
            return turn / 90
        }

        private fun send(image: Image) {
            if (failed) return
            frame[0] = quarterTurns().toByte()
            var o = HEADER_BYTES
            val planes = image.planes
            // Y: full resolution, one byte per pixel.
            val y = planes[0].buffer
            val yStride = planes[0].rowStride
            for (row in 0 until height) {
                y.position(row * yStride)
                y.get(frame, o, width)
                o += width
            }
            // U, then V: quarter resolution, possibly interleaved (pixel stride 2).
            for (p in 1..2) {
                val buf = planes[p].buffer
                val rowStride = planes[p].rowStride
                val pixelStride = planes[p].pixelStride
                for (row in 0 until height / 2) {
                    val base = row * rowStride
                    if (pixelStride == 1) {
                        buf.position(base)
                        buf.get(frame, o, width / 2)
                        o += width / 2
                    } else {
                        for (col in 0 until width / 2) frame[o++] = buf.get(base + col * pixelStride)
                    }
                }
            }
            lastFrameAt = android.os.SystemClock.uptimeMillis()
            runCatching { out.write(frame) }.onSuccess { frames.incrementAndGet() }.onFailure { machineGone() }
        }

        override fun close() {
            handler.removeCallbacks(watchdog)
            runCatching { session?.close() }
            runCatching { device?.close() }
            runCatching { reader.close() }
            thread.quitSafely()
        }
    }
}
