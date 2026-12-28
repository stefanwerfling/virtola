package app.virtola

import android.Manifest
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.FileObserver
import android.util.Log
import java.io.File
import org.json.JSONObject

/**
 * Connects a machine's sound to the phone. While a program in the machine
 * plays to "Phone (automatic)", PulseAudio streams it as raw PCM (48 kHz,
 * stereo, 16 bit) over a Unix socket, which this plays with Android's media
 * volume, wherever Android plays media. Each of the phone's outputs (HDMI,
 * USB, Bluetooth, wired, the speaker) is a sink of its own too, played on
 * that output only (see [Outputs]), so Linux can choose where sound goes.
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

        override fun started() {
            val part = machine.report.part(id)
            part.change {
                backend = "pulseaudio-socket"
                fallback = null
                val audio = machine.context.getSystemService(AudioManager::class.java)
                val features = machine.context.packageManager
                measured.put("speaker", "$RATE Hz, 2 channels, 16 bit")
                measured.put("microphone", "$RATE Hz, 1 channel, 16 bit")
                measured.put("phone_sample_rate", audio.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull() ?: 0)
                measured.put(
                    "phone_frames_per_buffer",
                    audio.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)?.toIntOrNull() ?: 0,
                )
                measured.put("low_latency", features.hasSystemFeature(android.content.pm.PackageManager.FEATURE_AUDIO_LOW_LATENCY))
                measured.put("pro_audio", features.hasSystemFeature(android.content.pm.PackageManager.FEATURE_AUDIO_PRO))
                measured.put("microphone_permission", hasMicrophonePermission(machine.context))
                listOf(
                    "speaker_streams", "speaker_seconds", "speaker_underruns",
                    "microphone_streams", "microphone_seconds", "microphone_errors", "microphone_asked",
                ).forEach { runtime.put(it, 0) }
                runtime.put("last_output", JSONObject.NULL)
            }
            start(machine.context, machine.id, machine.rootfs, part) { running.get() }
        }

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

    /** The phone's outputs for the machine, and the ones playing (see virtola-audio-watch). */
    private const val OUTPUTS = "tmp/virtola-outputs"
    private const val SINKS_ACTIVE = "tmp/virtola-sinks-active"

    /** Socket and flag file of the microphone (see virtola.pa, virtola-audio-watch). */
    private const val MIC_SOCKET = "tmp/virtola-mic.sock"
    private const val MIC_ACTIVE = "tmp/virtola-mic-active"
    private const val MIC_POLL_MS = 500L

    private fun hasMicrophonePermission(context: Context) = MachineServices.hasPermission(context, permission)

    /** Connects sound while [isRunning]; reconnects when PulseAudio restarts. */
    fun start(context: Context, machineId: String, rootfs: File, part: HardwareReport.Part, isRunning: () -> Boolean) {
        // Flags of an earlier run are stale.
        File(rootfs, SPEAKER_ACTIVE).delete()
        File(rootfs, MIC_ACTIVE).delete()
        File(rootfs, SINKS_ACTIVE).delete()
        startSpeaker(machineId, rootfs, part, isRunning)
        Outputs(context.applicationContext, machineId, rootfs, part, isRunning).start()
        startMicrophone(context.applicationContext, machineId, rootfs, part, isRunning)
    }

    /** What Android played the sound on (the report's "last_output"). */
    private fun output(type: Int?) = when (type) {
        null -> "unknown"
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "speaker"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "earpiece"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET -> "wired"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "bluetooth"
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> "usb"
        else -> if (android.os.Build.VERSION.SDK_INT >= 31 && type == AudioDeviceInfo.TYPE_BLE_HEADSET) "bluetooth" else "type $type"
    }

    private fun startSpeaker(machineId: String, rootfs: File, part: HardwareReport.Part, isRunning: () -> Boolean) {
        val flag = File(rootfs, SPEAKER_ACTIVE)
        play(
            "audio-$machineId", File(rootfs, SOCKET), flag, part, isRunning,
            active = { runCatching { flag.readText().trim() == "1" }.getOrDefault(false) },
            device = { null },
        )
    }

    /**
     * Plays [socket]'s sound whenever [active] (watching [flag]), on [device]
     * if it gives one, until [isRunning] is false.
     */
    private fun play(
        threadName: String,
        socket: File,
        flag: File,
        part: HardwareReport.Part,
        isRunning: () -> Boolean,
        active: () -> Boolean,
        device: () -> AudioDeviceInfo?,
    ) {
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
                    runCatching { stream(socket, part, active, device()) }.onFailure {
                        Log.d(TAG, "No sound stream yet: ${it.message}")
                        Thread.sleep(RETRY_MS)
                    }
                }
            } finally {
                observer.stopWatching()
            }
        }.apply { name = threadName; isDaemon = true }.start()
    }

    /** Plays the machine's sound until it has been quiet for [SPEAKER_HOLD_MS]. */
    private fun stream(socket: File, part: HardwareReport.Part, active: () -> Boolean, device: AudioDeviceInfo?) {
        LocalSocket().use { s ->
            s.connect(LocalSocketAddress(socket.path, LocalSocketAddress.Namespace.FILESYSTEM))
            val input = s.inputStream
            val buf = ByteArray(8192)
            // PulseAudio closes the connection at once when its output is not
            // set up yet, so only create a player once sound actually arrives.
            var n = input.read(buf)
            if (n < 0) return
            val track = createTrack()
            if (device != null) track.preferredDevice = device
            val begun = System.currentTimeMillis()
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
                val underruns = runCatching { track.underrunCount.toLong() }.getOrDefault(0)
                val routed = runCatching { track.routedDevice?.type }.getOrNull()
                part.change {
                    count("speaker_streams")
                    count("speaker_seconds", (System.currentTimeMillis() - begun) / 1000)
                    count("speaker_underruns", underruns)
                    runtime.put("last_output", output(routed))
                }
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

    /**
     * The phone's sound outputs as sinks of their own in the machine: lists
     * them in [OUTPUTS] as they come and go ("<key> <description>" per line;
     * virtola-audio-watch adds a sink virtola_out_<key> for each), and plays
     * each sink on its output while it plays.
     */
    private class Outputs(
        context: Context,
        private val machineId: String,
        private val rootfs: File,
        private val part: HardwareReport.Part,
        private val isRunning: () -> Boolean,
    ) {
        private val audio = context.getSystemService(AudioManager::class.java)
        private val main = android.os.Handler(android.os.Looper.getMainLooper())
        /** Key -> the output it plays on, as last listed. */
        @Volatile private var devices: Map<String, AudioDeviceInfo> = emptyMap()
        /** Keys with a thread playing them (main thread). */
        private val players = HashSet<String>()
        private var listed: String? = null
        private val sinksActive = File(rootfs, SINKS_ACTIVE)

        private val callback = object : android.media.AudioDeviceCallback() {
            override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = refresh()
            override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = refresh()
        }

        fun start() {
            main.post {
                audio.registerAudioDeviceCallback(callback, main)
                refresh()
            }
            // Lets go of Android's callback once the machine has stopped.
            Thread {
                while (isRunning()) Thread.sleep(RETRY_MS)
                main.post { audio.unregisterAudioDeviceCallback(callback) }
            }.apply { name = "audio-outputs-$machineId"; isDaemon = true }.start()
        }

        private fun refresh() {
            if (!isRunning()) return
            val found = LinkedHashMap<String, Pair<String, AudioDeviceInfo>>()
            // Android lists some outputs more than once (profiles, addresses).
            val seen = HashSet<String>()
            val byKind = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .mapNotNull { d -> kind(d.type)?.let { it to d } }
                .filter { (kind, d) -> seen.add("$kind/${d.productName}") }
                .groupBy({ it.first }, { it.second })
            for ((kind, list) in byKind) {
                list.forEachIndexed { i, d ->
                    val key = if (list.size == 1) kind.key else "${kind.key}${i + 1}"
                    found[key] = description(kind, d) to d
                }
            }
            devices = found.mapValues { it.value.second }
            val text = found.entries.joinToString("") { (key, v) -> "$key ${v.first}\n" }
            if (text != listed) {
                listed = text
                val file = File(rootfs, OUTPUTS)
                val tmp = File(file.path + ".tmp")
                runCatching {
                    tmp.writeText(text)
                    tmp.renameTo(file)
                }.onFailure { Log.w(TAG, "Cannot list the outputs for $machineId", it) }
                Log.i(TAG, "$machineId: outputs ${found.keys}")
                part.change { runtime.put("outputs", org.json.JSONArray(found.values.map { it.first })) }
            }
            for (key in found.keys) {
                if (!players.add(key)) continue
                // Stays for the machine's run; idle while its output is gone.
                play(
                    "audio-$machineId-$key", File(rootfs, "tmp/virtola-audio-$key.sock"), sinksActive, part, isRunning,
                    active = { key in devices && isActive(key) },
                    device = { devices[key] },
                )
            }
        }

        private fun isActive(key: String) =
            runCatching { "virtola_out_$key" in sinksActive.readText().split(' ', '\n') }.getOrDefault(false)
    }

    private enum class Kind(val key: String, val label: String) {
        HDMI("hdmi", "HDMI"),
        USB("usb", "USB"),
        BLUETOOTH("bluetooth", "Bluetooth"),
        WIRED("wired", "Headphones"),
        DOCK("dock", "Dock"),
        SPEAKER("speaker", "Phone speaker"),
    }

    /** Outputs worth a sink of their own; not calls, the earpiece or internal ones. */
    private fun kind(type: Int): Kind? = when (type) {
        AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_HDMI_ARC, TYPE_HDMI_EARC -> Kind.HDMI
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_ACCESSORY -> Kind.USB
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_HEARING_AID, TYPE_BLE_HEADSET, TYPE_BLE_SPEAKER -> Kind.BLUETOOTH
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_LINE_ANALOG, AudioDeviceInfo.TYPE_LINE_DIGITAL, AudioDeviceInfo.TYPE_AUX_LINE -> Kind.WIRED
        AudioDeviceInfo.TYPE_DOCK, TYPE_DOCK_ANALOG -> Kind.DOCK
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> Kind.SPEAKER
        else -> null
    }

    /** "HDMI: LG TV", "Phone speaker"; quotes would end it early in PulseAudio. */
    private fun description(kind: Kind, d: AudioDeviceInfo): String {
        val name = d.productName?.toString().orEmpty().replace(Regex("[\"'\\\\\n]"), "").trim()
        return if (kind == Kind.SPEAKER || name.isEmpty() || name == android.os.Build.MODEL) kind.label
        else "${kind.label}: $name"
    }

    // AudioDeviceInfo types of newer Android versions than the oldest supported.
    private const val TYPE_BLE_HEADSET = 26
    private const val TYPE_BLE_SPEAKER = 27
    private const val TYPE_HDMI_EARC = 29
    private const val TYPE_DOCK_ANALOG = 31

    private fun startMicrophone(
        context: Context,
        machineId: String,
        rootfs: File,
        part: HardwareReport.Part,
        isRunning: () -> Boolean,
    ) {
        val flag = File(rootfs, MIC_ACTIVE)
        val socket = File(rootfs, MIC_SOCKET)
        fun wanted() = isRunning() && runCatching { flag.readText().trim() == "1" }.getOrDefault(false)
        Thread {
            var asked = false
            while (isRunning()) {
                val want = wanted()
                when {
                    !want -> asked = false
                    hasMicrophonePermission(context) -> {
                        val begun = System.currentTimeMillis()
                        var connected = false
                        val failure = runCatching { record(socket, ::wanted) { connected = true } }.exceptionOrNull()
                        failure?.let { Log.d(TAG, "Microphone stream ended: ${it.message}") }
                        // Not yet connected: PulseAudio is not ready, tried again shortly.
                        if (connected) part.change {
                            measured.put("microphone_permission", true)
                            count("microphone_streams")
                            count("microphone_seconds", (System.currentTimeMillis() - begun) / 1000)
                            if (failure != null) count("microphone_errors")
                        }
                    }
                    !asked -> MachineServices.askFor?.let {
                        asked = true
                        part.change { count("microphone_asked") }
                        it(Manifest.permission.RECORD_AUDIO)
                    }
                }
                Thread.sleep(MIC_POLL_MS)
            }
        }.apply { name = "mic-$machineId"; isDaemon = true }.start()
    }

    /** Sends the microphone to the machine while [wanted]. */
    @Suppress("MissingPermission") // checked by the caller
    private fun record(socket: File, wanted: () -> Boolean, connected: () -> Unit) {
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
                connected()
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
