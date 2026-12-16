package app.virtola

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.StatFs
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel

class MainActivity : FlutterActivity() {

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, CHANNEL)
            .setMethodCallHandler { call, result ->
                when (call.method) {
                    "hostInfo" -> result.success(hostInfo())
                    // Runtime backends (proot container, QEMU VM) follow in the next step.
                    "start", "stop" -> result.error(
                        "NOT_IMPLEMENTED",
                        "Starting machines is not implemented yet.",
                        null,
                    )
                    else -> result.notImplemented()
                }
            }
    }

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        // Debug hook: adb shell am start -n app.virtola/.MainActivity --es selftest <step>
        val step = intent?.getStringExtra("selftest")
        val debuggable =
            applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
        if (step != null && debuggable) runSelfTest(step)
    }

    private fun runSelfTest(step: String) = Thread {
        val log = { msg: String -> android.util.Log.i("VirtolaSelfTest", msg) }
        val runtime = ContainerRuntime(this)
        val id = "selftest"
        val r = when (step) {
            "install" -> runtime.installRootfs(id, java.io.File(filesDir, "rootfs.tar.xz"))
            else -> runtime.exec(id, step)
        }
        log("step=$step exit=${r.exitCode}")
        r.output.lines().takeLast(200).forEach { log(it) }
        log("done")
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
    }
}
