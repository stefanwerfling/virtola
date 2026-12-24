package app.virtola

import android.Manifest
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.FileObserver
import android.util.Log
import java.io.File

/**
 * Connects a machine's sound to the phone. While a program in the machine
 * plays to "Phone speaker", PulseAudio streams it as raw PCM (48 kHz, stereo,
 * 16 bit) over a Unix socket, which this plays with Android's media volume.
 * While a program records from "Phone microphone", this records the phone's
 * microphone (48 kHz, mono, 16 bit) into a second socket.
 *
 * virtola-audio-watch in the machine tells which of the two is in use, so
 * neither the phone's audio nor PulseAudio run while the machine is quiet.
 */
object AudioBridge : MachineServiceType {
    override val id = "audio"
    override val permission = Manifest.permission.RECORD_AUDIO
    override val foregroundType = android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE

    override fun open(machine: MachineServiceContext): MachineService = object : MachineService {
        private val running = java.util.concurrent.atomic.AtomicBoolean(true)

        override fun started() = start(machine.context, machine.id, machine.rootfs) { running.get() }

        override fun close() = running.set(false)
    }

    private const val TAG = "VirtolaAudio"

    /** The socket, relative to the root filesystem (see virtola.pa). */
    private const val SOCKET = "tmp/virtola-audio.sock"
    private const val RATE = 48000
    private const val FRAME_BYTES = 4
    private const val RETRY_MS = 2000L
    private const val SPEAKER_ACTIVE = "tmp/virtola-speaker-active"
    /** How long the speaker stays connected after the last sound, for tails and pauses. */
    private const val SPEAKER_HOLD_MS = 5000L
    private const val SPEAKER_CHECK_MS = 250L

    /** Socket and flag file of the microphone (see virtola.pa, virtola-audio-watch). */
    private const val MIC_SOCKET = "tmp/virtola-mic.sock"
    private const val MIC_ACTIVE = "tmp/virtola-mic-active"
    private const val MIC_POLL_MS = 500L

    private fun hasMicrophonePermission(context: Context) = MachineServices.hasPermission(context, permission)

    /** Connects sound while [isRunning]; reconnects when PulseAudio restarts. */
    fun start(context: Context, machineId: String, rootfs: File, isRunning: () -> Boolean) {
        // Flags of an earlier run are stale.
        File(rootfs, SPEAKER_ACTIVE).delete()
        File(rootfs, MIC_ACTIVE).delete()
        startSpeaker(machineId, rootfs, isRunning)
        startMicrophone(context.applicationContext, machineId, rootfs, isRunning)
    }

    private fun startSpeaker(machineId: String, rootfs: File, isRunning: () -> Boolean) {
        val socket = File(rootfs, SOCKET)
        val flag = File(rootfs, SPEAKER_ACTIVE)
        fun active() = runCatching { flag.readText().trim() == "1" }.getOrDefault(false)
        // Wakes the thread as soon as sound starts; polling would cut off its beginning.
        val changed = Object()
        val observer = object : FileObserver(flag.parentFile!!, MOVED_TO or CLOSE_WRITE) {
            override fun onEvent(event: Int, path: String?) {
                if (path == flag.name) synchronized(changed) { changed.notifyAll() }
            }
        }
        observer.startWatching()
        Thread {
            try {
                while (isRunning()) {
                    synchronized(changed) { if (!active()) changed.wait(RETRY_MS) }
                    if (!active() || !socket.exists()) continue
                    runCatching { stream(socket, ::active) }.onFailure {
                        Log.d(TAG, "No sound stream yet: ${it.message}")
                        Thread.sleep(RETRY_MS)
                    }
                }
            } finally {
                observer.stopWatching()
            }
        }.apply { name = "audio-$machineId"; isDaemon = true }.start()
    }

    /** Plays the machine's sound until it has been quiet for [SPEAKER_HOLD_MS]. */
    private fun stream(socket: File, active: () -> Boolean) {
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
                var checked = 0L
                var lastActive = System.currentTimeMillis()
                while (n >= 0) {
                    val now = System.currentTimeMillis()
                    if (now - checked >= SPEAKER_CHECK_MS) {
                        checked = now
                        if (active()) lastActive = now else if (now - lastActive >= SPEAKER_HOLD_MS) break
                    }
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
                    !asked -> MachineServices.askFor?.let { asked = true; it(Manifest.permission.RECORD_AUDIO) }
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
