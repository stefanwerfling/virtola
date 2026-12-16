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

class MainActivity : FlutterActivity() {

    private val main = Handler(Looper.getMainLooper())

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        val messenger = flutterEngine.dartExecutor.binaryMessenger
        val installer = Virtola.installer(this)
        val runner = Virtola.runner(this)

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
                            check(!runner.isRunning(id)) { "Stop the machine first." }
                            installer.delete(id)
                        }
                        main.post {
                            r.onSuccess { result.success(null) }
                                .onFailure { result.error("DELETE_FAILED", it.message, null) }
                        }
                    }.start()
                }
                "runningIds" -> result.success(runner.runningIds())
                "start" -> {
                    val id = call.argument<String>("id")!!
                    if (call.argument<String>("backend") != "container") {
                        result.error("NOT_SUPPORTED", "Virtual machines are not supported yet.", null)
                    } else {
                        requestNotificationPermission()
                        background(result) { runner.start(id) }
                    }
                }
                "stop" -> {
                    val id = call.argument<String>("id")!!
                    background(result) { runner.stop(id) }
                }
                else -> result.notImplemented()
            }
        }

        EventChannel(messenger, EVENTS).setStreamHandler(object : EventChannel.StreamHandler {
            private var unsubscribe: (() -> Unit)? = null

            override fun onListen(arguments: Any?, events: EventChannel.EventSink) {
                unsubscribe = EventBus.listen { events.success(it) }
            }

            override fun onCancel(arguments: Any?) {
                unsubscribe?.invoke()
                unsubscribe = null
            }
        })
    }

    /** Runs [work] off the UI thread and answers [result] on it. */
    private fun background(result: MethodChannel.Result, work: () -> Unit) = Thread {
        val r = runCatching(work)
        main.post {
            r.onSuccess { result.success(null) }
                .onFailure { result.error("FAILED", it.message ?: it.javaClass.simpleName, null) }
        }
    }.start()

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        // A notification posted before the grant stays hidden; post it again.
        ContainerService.update(this)
    }

    /** The service notification (with "Stop all") needs this on Android 13+. */
    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
        }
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
