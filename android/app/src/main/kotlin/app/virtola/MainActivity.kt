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
                    // Laufzeit-Backends (proot-Container, QEMU-VM) folgen im naechsten Schritt.
                    "start", "stop" -> result.error(
                        "NOT_IMPLEMENTED",
                        "Das Starten von Maschinen ist noch nicht implementiert.",
                        null,
                    )
                    else -> result.notImplemented()
                }
            }
    }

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
