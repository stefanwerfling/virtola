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
        super.onDestroy()
    }

    private fun refresh() {
        val (machines, installs) = activity(this)
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification(machines, installs))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        synchronized(lock) { pendingStart = false }
        if (intent?.action == ACTION_STOP_ALL) {
            Thread { Virtola.runner(this).stopAll() }.start()
        }
        val (machines, installs) = activity(this)
        if (machines == 0 && installs == 0 && intent?.action != ACTION_STOP_ALL) {
            // Must still call startForeground after startForegroundService.
            startInForeground(buildNotification(0, 0))
            stopSelf()
            return START_NOT_STICKY
        }
        startInForeground(buildNotification(machines, installs))
        return START_NOT_STICKY
    }

    private fun startInForeground(notification: Notification) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification)
            return
        }
        val special = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        // With the microphone type, machines can keep recording while
        // Virtola is in the background. Android only grants it while the app
        // is in the foreground, so it is added again whenever the desktop
        // shows (see allowMicrophone).
        if (AudioBridge.hasMicrophonePermission(this)) {
            val ok = runCatching {
                startForeground(NOTIFICATION_ID, notification, special or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            }.isSuccess
            if (ok) return
        }
        startForeground(NOTIFICATION_ID, notification, special)
    }

    private fun buildNotification(machines: Int, installs: Int): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Running machines", NotificationManager.IMPORTANCE_LOW),
        )
        val text = listOfNotNull(
            if (machines > 0) "$machines machine${if (machines == 1) "" else "s"} running" else null,
            if (installs > 0) "$installs being set up" else null,
        ).joinToString(" · ").ifEmpty { "Idle" }

        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val stopAll = PendingIntent.getService(
            this, 1,
            Intent(this, ContainerService::class.java).setAction(ACTION_STOP_ALL),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("Virtola")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .apply {
                if (machines > 0) {
                    addAction(
                        Notification.Action.Builder(null, "Stop all", stopAll).build(),
                    )
                }
            }
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "machines"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_STOP_ALL = "app.virtola.STOP_ALL"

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
         * Lets machines record from the microphone in the background too.
         * Call while Virtola is in the foreground and has microphone access.
         */
        fun allowMicrophone(context: Context) {
            val service = instance ?: return
            val (machines, installs) = activity(context)
            if (machines == 0 && installs == 0) return
            service.startInForeground(service.buildNotification(machines, installs))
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
