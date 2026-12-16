package app.virtola

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.util.Log
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodChannel

/** Process-wide runtime objects, so background work survives activity recreation. */
object Virtola {
    @Volatile private var installer: MachineInstaller? = null

    fun installer(context: Context): MachineInstaller = installer ?: synchronized(this) {
        installer ?: MachineInstaller(
            context.applicationContext,
            ContainerRuntime(context.applicationContext),
        ).also { installer = it }
    }
}

class MainActivity : FlutterActivity() {

    private val main = Handler(Looper.getMainLooper())

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        val messenger = flutterEngine.dartExecutor.binaryMessenger
        val installer = Virtola.installer(this)

        MethodChannel(messenger, CHANNEL).setMethodCallHandler { call, result ->
            when (call.method) {
                "hostInfo" -> result.success(hostInfo())
                "installedIds" -> result.success(installer.installedIds())
                "install" -> {
                    val id = call.argument<String>("id")!!
                    runCatching { MachineInstaller.validateId(id) }
                        .onSuccess { result.success(installer.install(id)) }
                        .onFailure { result.error("INVALID", it.message, null) }
                }
                "delete" -> {
                    val id = call.argument<String>("id")!!
                    // Deleting a rootfs can take a while; keep the UI thread free.
                    Thread {
                        val r = runCatching {
                            MachineInstaller.validateId(id)
                            installer.delete(id)
                        }
                        main.post {
                            r.onSuccess { result.success(null) }
                                .onFailure { result.error("DELETE_FAILED", it.message, null) }
                        }
                    }.start()
                }
                // Starting containers follows in the next step.
                "start", "stop" -> result.error(
                    "NOT_IMPLEMENTED",
                    "Starting machines is not implemented yet.",
                    null,
                )
                else -> result.notImplemented()
            }
        }

        EventChannel(messenger, EVENTS).setStreamHandler(object : EventChannel.StreamHandler {
            override fun onListen(arguments: Any?, events: EventChannel.EventSink) {
                installer.listener = { p ->
                    main.post {
                        events.success(
                            mapOf(
                                "type" to "install",
                                "id" to p.machineId,
                                "phase" to p.phase.name.lowercase(),
                                "fraction" to p.fraction,
                                "message" to p.message,
                            ),
                        )
                    }
                }
            }

            override fun onCancel(arguments: Any?) {
                installer.listener = null
            }
        })
    }

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        handleSelfTest(intent)
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        handleSelfTest(intent)
    }

    /**
     * Debug hook, logs to tag VirtolaSelfTest:
     *   adb shell am start -n app.virtola/.MainActivity --es selftest '<cmd>' [--es machine <id>]
     */
    private fun handleSelfTest(intent: android.content.Intent?) {
        val step = intent?.getStringExtra("selftest") ?: return
        val debuggable =
            applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
        if (debuggable) runSelfTest(intent.getStringExtra("machine") ?: "selftest", step)
    }

    private fun runSelfTest(id: String, command: String) = Thread {
        val r = ContainerRuntime(applicationContext).exec(id, command)
        Log.i(SELFTEST_TAG, "machine=$id exit=${r.exitCode}")
        r.output.lines().takeLast(200).forEach { Log.i(SELFTEST_TAG, it) }
        Log.i(SELFTEST_TAG, "done")
    }.start()

    private fun hostInfo(): Map<String, Any> {
        val mem = ActivityManager.MemoryInfo()
        (getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(mem)
        val stat = StatFs(filesDir.absolutePath)
        return mapOf(
            "cpuCores" to Runtime.getRuntime().availableProcessors(),
            "totalRamMb" to (mem.totalMem / (1024 * 1024)).toInt(),
            "freeStorageGb" to (stat.availableBytes / (1024L * 1024 * 1024)).toInt(),
            "abi" to (Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"),
        )
    }

    companion object {
        private const val CHANNEL = "app.virtola/host"
        private const val EVENTS = "app.virtola/events"
        private const val SELFTEST_TAG = "VirtolaSelfTest"
    }
}
