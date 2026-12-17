package app.virtola

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.util.Log
import java.io.File

/**
 * Connects a machine's sound to the phone. PulseAudio in the machine streams
 * its "Phone speaker" output as raw PCM (48 kHz, stereo, 16 bit) over a Unix
 * socket, which this plays with Android's media volume. While a program in
 * the machine records from "Phone microphone", this records the phone's
 * microphone (48 kHz, mono, 16 bit) into a second socket.
 */
object AudioBridge {
    private const val TAG = "VirtolaAudio"

    /** The socket, relative to the root filesystem (see virtola.pa). */
    private const val SOCKET = "tmp/virtola-audio.sock"
    private const val RATE = 48000
    private const val FRAME_BYTES = 4
    private const val RETRY_MS = 2000L

    /** Socket and flag file of the microphone (see virtola.pa, virtola-mic-watch). */
    private const val MIC_SOCKET = "tmp/virtola-mic.sock"
    private const val MIC_ACTIVE = "tmp/virtola-mic-active"
    private const val MIC_POLL_MS = 500L

    /**
     * Asks the user for microphone access; set by the visible desktop, since
     * only an activity can ask. Called on a background thread.
     */
    @Volatile var askForMicrophone: (() -> Unit)? = null

    fun hasMicrophonePermission(context: Context) =
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /** Connects sound while [isRunning]; reconnects when PulseAudio restarts. */
    fun start(context: Context, machineId: String, rootfs: File, isRunning: () -> Boolean) {
        startSpeaker(machineId, rootfs, isRunning)
        startMicrophone(context.applicationContext, machineId, rootfs, isRunning)
    }

    private fun startSpeaker(machineId: String, rootfs: File, isRunning: () -> Boolean) {
        val socket = File(rootfs, SOCKET)
        Thread {
            while (isRunning()) {
                if (socket.exists()) {
                    runCatching { stream(socket) }
                        .onFailure { Log.d(TAG, "No sound stream yet: ${it.message}") }
                }
                Thread.sleep(RETRY_MS)
            }
        }.apply { name = "audio-$machineId"; isDaemon = true }.start()
    }

    private fun stream(socket: File) {
        LocalSocket().use { s ->
            s.connect(LocalSocketAddress(socket.path, LocalSocketAddress.Namespace.FILESYSTEM))
            val input = s.inputStream
            val buf = ByteArray(8192)
            // PulseAudio closes the connection at once when its output is not
            // set up yet, so only create a player once sound actually arrives.
            var n = input.read(buf)
            if (n < 0) return
            val track = createTrack()
            try {
                track.play()
                var carry = 0 // bytes of an incomplete frame kept at the start of buf
                while (n >= 0) {
                    val total = carry + n
                    val whole = total - total % FRAME_BYTES
                    if (whole > 0) track.write(buf, 0, whole)
                    carry = total - whole
                    if (carry > 0) System.arraycopy(buf, whole, buf, 0, carry)
                    n = input.read(buf, carry, buf.size - carry)
                }
            } finally {
                runCatching { track.stop() }
                track.release()
            }
        }
    }

    private fun createTrack(): AudioTrack {
        val minBuffer = AudioTrack.getMinBufferSize(
            RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT,
        )
        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build(),
            )
            .setBufferSizeInBytes(minBuffer * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }

    private fun startMicrophone(context: Context, machineId: String, rootfs: File, isRunning: () -> Boolean) {
        val flag = File(rootfs, MIC_ACTIVE)
        val socket = File(rootfs, MIC_SOCKET)
        fun wanted() = isRunning() && runCatching { flag.readText().trim() == "1" }.getOrDefault(false)
        Thread {
            var asked = false
            while (isRunning()) {
                val want = wanted()
                when {
                    !want -> asked = false
                    hasMicrophonePermission(context) ->
                        runCatching { record(socket, ::wanted) }
                            .onFailure { Log.d(TAG, "Microphone stream ended: ${it.message}") }
                    !asked -> askForMicrophone?.let { asked = true; it() }
                }
                Thread.sleep(MIC_POLL_MS)
            }
        }.apply { name = "mic-$machineId"; isDaemon = true }.start()
    }

    /** Sends the microphone to the machine while [wanted]. */
    @Suppress("MissingPermission") // checked by the caller
    private fun record(socket: File, wanted: () -> Boolean) {
        val minBuffer = AudioRecord.getMinBufferSize(
            RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
        )
        val recorder = AudioRecord(
            MediaRecorder.AudioSource.MIC, RATE, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, minBuffer * 2,
        )
        try {
            LocalSocket().use { s ->
                s.connect(LocalSocketAddress(socket.path, LocalSocketAddress.Namespace.FILESYSTEM))
                val out = s.outputStream
                val buf = ByteArray(RATE / 50 * 2) // 20 ms
                recorder.startRecording()
                var checked = System.currentTimeMillis()
                while (true) {
                    val n = recorder.read(buf, 0, buf.size)
                    if (n < 0) throw IllegalStateException("AudioRecord error $n")
                    out.write(buf, 0, n)
                    val now = System.currentTimeMillis()
                    if (now - checked >= MIC_POLL_MS) {
                        if (!wanted()) break
                        checked = now
                    }
                }
            }
        } finally {
            runCatching { recorder.stop() }
            recorder.release()
        }
    }
}
