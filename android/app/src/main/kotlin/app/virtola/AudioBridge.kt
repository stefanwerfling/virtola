package app.virtola

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.util.Log
import java.io.File

/**
 * Plays a machine's sound on the phone. PulseAudio in the machine streams
 * its "Phone speaker" output as raw PCM (48 kHz, stereo, 16 bit) over a
 * Unix socket; this plays it with Android's media volume.
 */
object AudioBridge {
    private const val TAG = "VirtolaAudio"

    /** The socket, relative to the root filesystem (see virtola.pa). */
    private const val SOCKET = "tmp/virtola-audio.sock"
    private const val RATE = 48000
    private const val FRAME_BYTES = 4
    private const val RETRY_MS = 2000L

    /** Streams sound while [isRunning]; reconnects when PulseAudio restarts. */
    fun start(machineId: String, rootfs: File, isRunning: () -> Boolean) {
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
}
