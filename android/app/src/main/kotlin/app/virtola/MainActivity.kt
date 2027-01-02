package app.virtola

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.util.Log
import android.view.RoundedCorner
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodChannel

class MainActivity : FlutterActivity() {

    private val main = Handler(Looper.getMainLooper())

    // The usage figures are only shown here; measuring costs CPU time.
    override fun onResume() {
        super.onResume()
        Virtola.monitor(this).watched = true
    }

    override fun onPause() {
        Virtola.monitor(this).watched = false
        super.onPause()
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        val messenger = flutterEngine.dartExecutor.binaryMessenger
        val installer = Virtola.installer(this)
        val runner = Virtola.runner(this)

        MethodChannel(messenger, CHANNEL).setMethodCallHandler { call, result ->
            when (call.method) {
                "hostInfo" -> result.success(hostInfo())
                "pairWiiRemote" -> withBluetooth { allowed ->
                    if (!allowed) return@withBluetooth result.success(mapOf("outcome" to "permission"))
                    val another = call.argument<Boolean>("another") ?: false
                    WiiRemotePairing.start(this, another) { r ->
                        result.success(
                            mapOf("outcome" to r.outcome.key, "name" to r.name, "connected" to r.connected),
                        )
                    }
                }
                "cancelWiiRemotePairing" -> {
                    WiiRemotePairing.cancel()
                    result.success(null)
                }
                "childProcessesLimited" -> result.success(childProcessesLimited())
                "storageAccess" -> result.success(hasStorageAccess())
                "requestStorageAccess" -> {
                    requestStorageAccess()
                    result.success(null)
                }
                "batteryOptimized" -> {
                    val power = getSystemService(android.os.PowerManager::class.java)
                    result.success(!power.isIgnoringBatteryOptimizations(packageName))
                }
                "requestBatteryExemption" -> {
                    // Android's own dialog: "Let app always run in background?"
                    val opened = runCatching {
                        startActivity(
                            android.content.Intent(
                                android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                android.net.Uri.parse("package:$packageName"),
                            ),
                        )
                    }.isSuccess
                    result.success(opened)
                }
                "openDeveloperOptions" -> {
                    val opened = runCatching {
                        startActivity(
                            android.content.Intent(
                                android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS,
                            ),
                        )
                    }.isSuccess
                    result.success(opened)
                }
                "installedIds" -> result.success(installer.installedIds())
                "outdatedIds" -> result.success(installer.outdatedIds())
                "templates" -> result.success(Templates.all(this).map { it.toMap() })
                // Network and files: off the main thread.
                "templateCatalog" -> {
                    val refresh = call.argument<Boolean>("refresh") ?: true
                    Thread {
                        val c = Templates.catalog(this, refresh)
                        main.post {
                            result.success(mapOf(
                                "entries" to c.entries.map { it.toMap() },
                                "offline" to c.offline,
                                "error" to c.error,
                            ))
                        }
                    }.apply { name = "template-catalog" }.start()
                }
                "downloadTemplate", "deleteTemplate" -> {
                    val id = call.argument<String>("id")!!
                    Thread {
                        val r = runCatching {
                            if (call.method == "downloadTemplate") Templates.download(this, id, installer)
                            else Templates.delete(this, id, installer)
                        }
                        main.post {
                            r.onSuccess { result.success(null) }
                                .onFailure { result.error("TEMPLATE_FAILED", it.message ?: it.javaClass.simpleName, null) }
                        }
                    }.apply { name = "template-$id" }.start()
                }
                "install" -> {
                    val id = call.argument<String>("id")!!
                    val template = call.argument<String>("template") ?: Templates.DEFAULT
                    runCatching { MachineInstaller.validateId(id); Templates.validateId(template) }
                        .onSuccess {
                            val locale = MachineInstaller.checkedLocale(call.argument<String>("language"))
                            result.success(installer.install(id, locale, template))
                        }
                        .onFailure { result.error("INVALID", it.message, null) }
                }
                "delete" -> {
                    val id = call.argument<String>("id")!!
                    // Deleting a rootfs can take a while; keep the UI thread free.
                    Thread {
                        val r = runCatching {
                            MachineInstaller.validateId(id)
                            installer.delete(id)
                            HomeVault.deleteDeviceKey(id)
                        }
                        main.post {
                            r.onSuccess { result.success(null) }
                                .onFailure { result.error("DELETE_FAILED", it.message, null) }
                        }
                    }.start()
                }
                "sessions" -> result.success(runner.sessions())
                "deviceSecure" -> result.success(UserAuth.deviceSecure(this))
                "authenticate" -> UserAuth.authenticate(
                    this,
                    call.argument<String>("title") ?: "Unlock",
                    call.argument<String>("subtitle"),
                ) { result.success(it) }
                "homeInfo" -> {
                    val id = call.argument<String>("id")!!
                    MachineInstaller.validateId(id)
                    result.success(mapOf("encrypted" to runner.isEncrypted(id), "deviceKey" to runner.hasDeviceKey(id)))
                }
                "encryptHome" -> {
                    val id = call.argument<String>("id")!!
                    val password = call.argument<String>("password")!!
                    val deviceAuth = call.argument<Boolean>("deviceAuth") ?: false
                    background(result) { runner.encryptHome(id, password, deviceAuth) }
                }
                "decryptHome" -> {
                    val id = call.argument<String>("id")!!
                    background(result) { runner.decryptHome(id, call.argument<String>("password")) }
                }
                "changeHomePassword" -> {
                    val id = call.argument<String>("id")!!
                    val newPassword = call.argument<String>("newPassword")!!
                    val deviceAuth = call.argument<Boolean>("deviceAuth") ?: false
                    background(result) {
                        runner.changeHomePassword(id, call.argument<String>("password"), newPassword, deviceAuth)
                    }
                }
                "exportMachine" -> {
                    val id = call.argument<String>("id")!!
                    val name = call.argument<String>("name") ?: "Machine"
                    val config = org.json.JSONObject(call.argument<Map<String, Any?>>("config")!!)
                    val intent = android.content.Intent(android.content.Intent.ACTION_CREATE_DOCUMENT)
                        .addCategory(android.content.Intent.CATEGORY_OPENABLE)
                        .setType("application/gzip")
                        .putExtra(android.content.Intent.EXTRA_TITLE, "$name.virtola.tar.gz")
                    pickDocument(intent) { uri ->
                        if (uri == null) return@pickDocument result.success(false)
                        runCatching { installer.export(id, config, uri) }
                            .onSuccess { result.success(true) }
                            .onFailure { result.error("FAILED", it.message, null) }
                    }
                }
                // A template file: chosen and checked first, stored once confirmed.
                "pickTemplateFile" -> {
                    val intent = android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT)
                        .addCategory(android.content.Intent.CATEGORY_OPENABLE)
                        .setType("*/*")
                    pickDocument(intent) { uri ->
                        if (uri == null) return@pickDocument result.success(null)
                        Thread {
                            val r = runCatching {
                                val (entry, _) = Templates.readFile(readDocument(uri, Templates.MAX_FILE))
                                entry.toMap() + mapOf("uri" to uri.toString())
                            }
                            main.post {
                                r.onSuccess { result.success(it) }
                                    .onFailure { result.error("TEMPLATE_FAILED", it.message ?: it.javaClass.simpleName, null) }
                            }
                        }.apply { name = "template-file" }.start()
                    }
                }
                "loadTemplateFile" -> {
                    val uri = android.net.Uri.parse(call.argument<String>("uri")!!)
                    Thread {
                        val r = runCatching {
                            Templates.installFile(this, readDocument(uri, Templates.MAX_FILE), installer)
                        }
                        main.post {
                            r.onSuccess { result.success(null) }
                                .onFailure { result.error("TEMPLATE_FAILED", it.message ?: it.javaClass.simpleName, null) }
                        }
                    }.apply { name = "template-file" }.start()
                }
                "pickImport" -> {
                    val intent = android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT)
                        .addCategory(android.content.Intent.CATEGORY_OPENABLE)
                        .setType("*/*")
                    pickDocument(intent) { uri ->
                        if (uri == null) return@pickDocument result.success(null)
                        Thread {
                            val r = runCatching {
                                val preview = MachineArchive.readConfig(this, uri)
                                val (name, size) = documentInfo(uri)
                                mapOf(
                                    "uri" to uri.toString(),
                                    "config" to preview.config.toString(),
                                    "configDigest" to preview.digest,
                                    "fileName" to name,
                                    "size" to size,
                                    "freeBytes" to StatFs(filesDir.absolutePath).availableBytes,
                                )
                            }
                            main.post {
                                r.onSuccess { result.success(it) }
                                    .onFailure { result.error("FAILED", it.message, null) }
                            }
                        }.start()
                    }
                }
                "importMachine" -> {
                    val id = call.argument<String>("id")!!
                    val uri = android.net.Uri.parse(call.argument<String>("uri")!!)
                    runCatching { installer.import(id, uri, call.argument<String>("configDigest")!!) }
                        .onSuccess { result.success(null) }
                        .onFailure { result.error("FAILED", it.message, null) }
                }
                "checkHomeKey" -> {
                    val id = call.argument<String>("id")!!
                    MachineInstaller.validateId(id)
                    background(result) { runner.checkHomeKey(id, call.argument<String>("password")) }
                }
                "preview" -> {
                    val id = call.argument<String>("id")!!
                    if (runCatching { MachineInstaller.validateId(id) }.isFailure) {
                        result.success(null)
                    } else {
                        Thread {
                            val jpeg = runCatching { runner.preview(id) }.getOrNull()
                            main.post { result.success(jpeg) }
                        }.start()
                    }
                }
                "setupLog" -> {
                    val id = call.argument<String>("id")!!
                    if (runCatching { MachineInstaller.validateId(id) }.isFailure) {
                        result.success(null)
                    } else {
                        Thread {
                            val text = runCatching { installer.setupLog(id) }.getOrNull()
                            main.post { result.success(text) }
                        }.start()
                    }
                }
                "refreshDisk" -> {
                    val monitor = Virtola.monitor(this)
                    call.argument<List<String>>("ids").orEmpty()
                        .filter { runCatching { MachineInstaller.validateId(it) }.isSuccess }
                        .forEach(monitor::refreshDisk)
                    result.success(null)
                }
                "start" -> {
                    val id = call.argument<String>("id")!!
                    if (call.argument<String>("backend") != "container") {
                        result.error("NOT_SUPPORTED", "Virtual machines are not supported yet.", null)
                    } else {
                        requestNotificationPermission()
                        val margin = screenMargin(call.argument<String>("screenMargin"))
                        val (w, h) = desktopSize(margin)
                        val share = call.argument<Boolean>("shareStorage") ?: false
                        val gpu = call.argument<Boolean>("useGpu") ?: true
                        val locked = call.argument<Boolean>("locked") ?: false
                        val password = call.argument<String>("password")
                        val locale = MachineInstaller.checkedLocale(call.argument<String>("language"))
                        val limits = MachineLimits(
                            cores = call.argument<Int>("cpuCores") ?: 0,
                            memoryMb = call.argument<Int>("ramMb") ?: 0,
                            diskMb = (call.argument<Int>("diskGb") ?: 0) * 1024,
                        )
                        background(result) {
                            val name = call.argument<String>("name")?.take(80) ?: id
                            runner.start(id, w, h, margin, share, gpu, locked, password, locale, name, limits)
                        }
                    }
                }
                "openDesktop" -> {
                    val id = call.argument<String>("id")!!
                    if (!runner.isRunning(id)) {
                        result.error("NOT_RUNNING", "The machine is not running.", null)
                    } else {
                        startActivity(
                            android.content.Intent(this, DesktopActivity::class.java)
                                .putExtra(DesktopActivity.EXTRA_MACHINE, id)
                                .putExtra(DesktopActivity.EXTRA_LOCKED, call.argument<Boolean>("locked") ?: false),
                        )
                        result.success(null)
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
                // A setup that went on while the list was closed shows again.
                installer.replayProgress()
            }

            override fun onCancel(arguments: Any?) {
                unsubscribe?.invoke()
                unsubscribe = null
            }
        })
    }

    /**
     * Desktop size for a new session: the current display in landscape. On
     * dense phone screens it is scaled down to about 720 lines so text stays
     * readable; DeX monitors (low density) stay 1:1.
     */
    private fun desktopSize(margin: Int): Pair<Int, Int> {
        val metrics = resources.displayMetrics
        val (w, h) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            windowManager.maximumWindowMetrics.bounds.let { it.width() to it.height() }
        } else {
            metrics.widthPixels to metrics.heightPixels
        }
        // The margin is kept free on every side, so the X screen is smaller.
        val long = maxOf(w, h) - 2 * margin
        val short = minOf(w, h) - 2 * margin
        val scale = if (metrics.density >= 2f) (short / 720f).coerceIn(1f, 2f) else 1f
        // Even sizes keep the framebuffer lines aligned.
        return ((long / scale).toInt() and 1.inv()) to ((short / scale).toInt() and 1.inv())
    }

    /** Whether machines can mount the phone's shared storage. */
    private fun hasStorageAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            android.os.Environment.isExternalStorageManager()
        } else {
            checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        }

    /** Opens Android's "All files access" page for Virtola (or asks, before Android 11). */
    private fun requestStorageAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val forApp = android.content.Intent(
                android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                android.net.Uri.parse("package:$packageName"),
            )
            runCatching { startActivity(forApp) }.onFailure {
                startActivity(
                    android.content.Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION),
                )
            }
        } else {
            requestPermissions(
                arrayOf(
                    android.Manifest.permission.READ_EXTERNAL_STORAGE,
                    android.Manifest.permission.WRITE_EXTERNAL_STORAGE,
                ),
                STORAGE_REQUEST,
            )
        }
    }

    /**
     * Whether Android (12+) kills apps with many child processes (the
     * "phantom process" limit of 32). A desktop session has far more, so it
     * gets killed after about a minute unless the user turns off the limit
     * in the developer options ("Disable child process restrictions"). That
     * switch is stored as a feature flag system property.
     */
    private fun childProcessesLimited(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        val flag = runCatching {
            ProcessBuilder("/system/bin/getprop", PHANTOM_FLAG_PROPERTY)
                .redirectErrorStream(true)
                .start()
                .inputStream.bufferedReader().use { it.readText().trim() }
        }.getOrNull()
        return flag != "false"
    }

    /**
     * Free space around the desktop in device pixels, so that panels and
     * menus do not end up under rounded screen corners. "auto" keeps the
     * corners' curve clear (nothing on displays with square corners).
     */
    private fun screenMargin(setting: String?): Int {
        val density = resources.displayMetrics.density
        return when (setting) {
            "none" -> 0
            "small" -> (12 * density).toInt()
            "medium" -> (24 * density).toInt()
            "large" -> (40 * density).toInt()
            else -> autoScreenMargin()
        }
    }

    private fun autoScreenMargin(): Int {
        val metrics = resources.displayMetrics
        // Phones have rounded corners even when they do not report them
        // (Samsung reports radius 0); external monitors (DeX) are square.
        @Suppress("DEPRECATION")
        val displayId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display?.displayId
        } else {
            windowManager.defaultDisplay.displayId
        }
        val builtInPhoneScreen =
            displayId == android.view.Display.DEFAULT_DISPLAY && metrics.density >= 2f
        val fallback = if (builtInPhoneScreen) (16 * metrics.density).toInt() else 0
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return fallback
        val insets = window.decorView.rootWindowInsets ?: return fallback
        val radius = listOf(
            RoundedCorner.POSITION_TOP_LEFT,
            RoundedCorner.POSITION_TOP_RIGHT,
            RoundedCorner.POSITION_BOTTOM_LEFT,
            RoundedCorner.POSITION_BOTTOM_RIGHT,
        ).maxOf { insets.getRoundedCorner(it)?.radius ?: 0 }
        if (radius == 0) return fallback
        // A square inset by 1 - 1/sqrt(2) of the radius touches the curve.
        return (radius * 0.3f).toInt()
    }

    /** Runs [work] off the UI thread and answers [result] on it. */
    private fun background(result: MethodChannel.Result, work: () -> Unit) = Thread {
        val r = runCatching(work)
        main.post {
            r.onSuccess { result.success(null) }
                .onFailure {
                    val code = (it as? HomeVault.VaultException)?.code ?: "FAILED"
                    result.error(code, it.message ?: it.javaClass.simpleName, null)
                }
        }
    }.start()

    private var pendingDocument: ((android.net.Uri?) -> Unit)? = null

    /** A picked document's bytes, at most [max]. */
    private fun readDocument(uri: android.net.Uri, max: Int): ByteArray {
        val input = contentResolver.openInputStream(uri) ?: throw java.io.IOException("Cannot read the file")
        input.use {
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = it.read(buf)
                if (n < 0) return out.toByteArray()
                out.write(buf, 0, n)
                if (out.size() > max) throw java.io.IOException("The file is too large for a template.")
            }
        }
    }

    /** Lets the user choose a file to save to or open, with Android's picker. */
    @Suppress("DEPRECATION")
    private fun pickDocument(intent: android.content.Intent, done: (android.net.Uri?) -> Unit) {
        pendingDocument?.invoke(null)
        pendingDocument = done
        startActivityForResult(intent, REQUEST_DOCUMENT)
    }

    @Deprecated("Needed for the screen lock prompt before Android 11 and the file picker")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        if (requestCode == REQUEST_DOCUMENT) {
            val done = pendingDocument
            pendingDocument = null
            done?.invoke(if (resultCode == RESULT_OK) data?.data else null)
            return
        }
        if (UserAuth.onActivityResult(requestCode, resultCode)) return
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == BLUETOOTH_REQUEST) {
            val done = pendingBluetooth
            pendingBluetooth = null
            done?.invoke(hasBluetooth())
        }
        // A notification posted before the grant stays hidden; post it again.
        ContainerService.update(this)
    }

    private var pendingBluetooth: ((Boolean) -> Unit)? = null

    private fun hasBluetooth() = BluetoothBridge.permissions.all {
        checkSelfPermission(it) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    /** Runs [then] with whether Virtola may search for and pair Bluetooth devices, asking first. */
    private fun withBluetooth(then: (Boolean) -> Unit) {
        if (hasBluetooth()) return then(true)
        pendingBluetooth?.invoke(false)
        pendingBluetooth = then
        requestPermissions(BluetoothBridge.permissions, BLUETOOTH_REQUEST)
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
        Log.i(SELFTEST_TAG, "machine=$id exit=${r.exitCode} timed_out=${r.timedOut}")
        r.output.lines().takeLast(200).forEach { Log.i(SELFTEST_TAG, it) }
        Log.i(SELFTEST_TAG, "done")
    }.start()

    /** A picked document's display name and size, where the provider tells them. */
    private fun documentInfo(uri: android.net.Uri): Pair<String?, Long?> =
        contentResolver.query(
            uri,
            arrayOf(android.provider.OpenableColumns.DISPLAY_NAME, android.provider.OpenableColumns.SIZE),
            null,
            null,
            null,
        )?.use {
            if (!it.moveToFirst()) return@use null
            (if (it.isNull(0)) null else it.getString(0)) to (if (it.isNull(1)) null else it.getLong(1))
        } ?: (null to null)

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
        private const val STORAGE_REQUEST = 2
        private const val REQUEST_DOCUMENT = 3
        private const val BLUETOOTH_REQUEST = 4
        private const val PHANTOM_FLAG_PROPERTY =
            "persist.sys.fflag.override.settings_enable_monitor_phantom_procs"
    }
}
