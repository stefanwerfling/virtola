package app.virtola

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/**
 * Foreground service that keeps the app process alive while machines run or
 * are being set up. It stops itself when nothing is active.
 */
class ContainerService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onDestroy() {
        instance = null
        keepAwake(false)
        super.onDestroy()
    }

    // Setting up downloads hundreds of packages for half an hour or more. A
    // foreground service alone does not stop the phone from sleeping when the
    // screen goes off; apt then stalls and its downloads time out.
    private var wakeLock: android.os.PowerManager.WakeLock? = null
    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null

    private fun keepAwake(awake: Boolean) {
        if (awake && wakeLock == null) {
            wakeLock = getSystemService(android.os.PowerManager::class.java)
                .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "Virtola:setup")
                .apply { setReferenceCounted(false); acquire(WAKE_TIMEOUT_MS) }
            wifiLock = runCatching {
                @Suppress("DEPRECATION")
                getSystemService(android.net.wifi.WifiManager::class.java)
                    .createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "Virtola:setup")
                    .apply { setReferenceCounted(false); acquire() }
            }.getOrNull()
        } else if (!awake) {
            wakeLock?.takeIf { it.isHeld }?.release()
            wakeLock = null
            wifiLock?.takeIf { it.isHeld }?.release()
            wifiLock = null
        }
    }

    private fun refresh() {
        val (_, installs) = activity(this)
        keepAwake(installs > 0)
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        synchronized(lock) { pendingStart = false }
        if (intent?.action == ACTION_STOP_ALL) {
            Thread { Virtola.runner(this).stopAll() }.start()
        }
        val (machines, installs) = activity(this)
        if (machines == 0 && installs == 0 && intent?.action != ACTION_STOP_ALL) {
            // Must still call startForeground after startForegroundService.
            startInForeground(buildNotification())
            stopSelf()
            return START_NOT_STICKY
        }
        startInForeground(buildNotification())
        keepAwake(installs > 0)
        return START_NOT_STICKY
    }

    private fun startInForeground(notification: Notification) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification)
            return
        }
        val special = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        // With the microphone and camera types, machines can keep using them
        // while Virtola is in the background. Android only grants them while
        // the app is in the foreground, so they are added again whenever the
        // desktop shows (see allowDevices).
        var devices = 0
        if (AudioBridge.hasMicrophonePermission(this)) devices = devices or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        if (CameraBridge.hasPermission(this)) devices = devices or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        if (devices != 0 && runCatching { startForeground(NOTIFICATION_ID, notification, special or devices) }.isSuccess) {
            return
        }
        startForeground(NOTIFICATION_ID, notification, special)
    }

    /**
     * Lists the running machines by name. Tapping opens the desktop when one
     * runs (the machine list otherwise); each machine has an "Open" button.
     */
    private fun buildNotification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Running machines", NotificationManager.IMPORTANCE_LOW),
        )
        val machines = Virtola.runner(this).active()
        val installs = Virtola.installer(this).activeCount()
        val setup = if (installs > 0) "$installs being set up" else null
        val title = when (machines.size) {
            0 -> "Virtola"
            1 -> machines.single().name
            else -> "${machines.size} machines running"
        }
        val text = listOfNotNull(
            if (machines.size == 1) "Running · tap to open the desktop" else null,
            if (machines.size > 1) machines.joinToString(", ") { it.name } else null,
            setup,
        ).joinToString(" · ").ifEmpty { "Idle" }

        val list = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        fun desktop(m: MachineRunner.Active) = PendingIntent.getActivity(
            // One request code per machine, so the intents stay apart.
            this, 100 + (m.id.hashCode() and 0xffff),
            DesktopActivity.intent(this, m),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopAll = PendingIntent.getService(
            this, 1,
            Intent(this, ContainerService::class.java).setAction(ACTION_STOP_ALL),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(machines.singleOrNull()?.let(::desktop) ?: list)
            .setOngoing(true)
            .apply {
                if (machines.size > 1) {
                    setStyle(
                        Notification.InboxStyle().also { style ->
                            machines.forEach { style.addLine(it.name) }
                            setup?.let(style::addLine)
                        },
                    )
                }
                // Notifications show at most three buttons.
                val opens = if (machines.size == 1) emptyList() else machines.take(2)
                for (m in opens) {
                    addAction(Notification.Action.Builder(null, "Open ${m.name}", desktop(m)).build())
                }
                if (machines.size == 1) {
                    addAction(Notification.Action.Builder(null, "Open", desktop(machines.single())).build())
                }
                if (machines.isNotEmpty()) {
                    addAction(Notification.Action.Builder(null, "Stop all", stopAll).build())
                }
            }
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "machines"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_STOP_ALL = "app.virtola.STOP_ALL"
        /** Upper bound in case a setup hangs for good. */
        private const val WAKE_TIMEOUT_MS = 3 * 60 * 60 * 1000L

        private fun activity(context: Context) =
            Virtola.runner(context).activeCount() to Virtola.installer(context).activeCount()

        @Volatile private var instance: ContainerService? = null
        private val lock = Any()

        /**
         * True between startForegroundService() and onStartCommand(). Stopping
         * the service in that window crashes the app, because it never got to
         * call startForeground(); onStartCommand() stops it itself instead.
         */
        private var pendingStart = false

        /**
         * Lets machines use the microphone and camera in the background too.
         * Call while Virtola is in the foreground and has access to them.
         */
        fun allowDevices(context: Context) {
            val service = instance ?: return
            val (machines, installs) = activity(context)
            if (machines == 0 && installs == 0) return
            service.startInForeground(service.buildNotification())
        }

        /** Starts, refreshes or stops the service to match current activity. */
        fun update(context: Context) = synchronized(lock) {
            val (machines, installs) = activity(context)
            val intent = Intent(context, ContainerService::class.java)
            val running = instance
            when {
                pendingStart -> Unit // onStartCommand() will look at the new state
                machines == 0 && installs == 0 -> {
                    if (running != null) context.stopService(intent)
                }
                // Starting a foreground service from the background is not
                // allowed (Android 12+), so a running one is only refreshed.
                running != null -> running.refresh()
                else -> runCatching { context.startForegroundService(intent) }
                    .onSuccess { pendingStart = true }
                    .onFailure { android.util.Log.w("Virtola", "Cannot start service", it) }
            }
        }
    }
}
