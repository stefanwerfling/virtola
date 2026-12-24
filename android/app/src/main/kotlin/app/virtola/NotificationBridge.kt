package app.virtola

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.Icon
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Build
import android.system.Os
import android.system.OsConstants
import android.text.Html
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Shows a machine's desktop notifications on the phone, with their
 * buttons. notify-bridge.py in the machine serves the notifications (and
 * passes them on to the desktop's own server, which still shows them) and
 * sends each here over a Unix socket in the machine's /tmp (protocol in
 * notify-bridge.py). A button pressed, the notification tapped or swiped
 * away on the phone goes back to the program that sent it, and one closed
 * in the machine goes from the phone. If the desktop's server got its name
 * first, the script only mirrors it: no buttons then ("mode" in the report).
 *
 * While the machine's desktop is on screen, its notifications show there
 * and are not posted on the phone as well.
 */
object NotificationBridge : MachineServiceType {
    private const val TAG = "VirtolaNotify"

    /** Relative to the root filesystem (SOCKET in notify-bridge.py). */
    private const val SOCKET = "tmp/virtola-notify.sock"
    private const val CHANNEL = "machine-notifications"
    private const val URGENT_CHANNEL = "machine-notifications-urgent"
    private const val ACTION_DISMISSED = "app.virtola.NOTIFICATION_DISMISSED"
    private const val ACTION_INVOKED = "app.virtola.NOTIFICATION_ACTION"
    private const val EXTRA_MACHINE = "machine"
    private const val EXTRA_ID = "id"
    private const val EXTRA_KEY = "key"
    /** On DesktopActivity's intent: the notification tapped to open it. */
    const val EXTRA_NOTIFICATION = "app.virtola.notification"
    const val EXTRA_NOTIFICATION_MACHINE = "app.virtola.notification_machine"
    /** Android shows at most three buttons. */
    private const val MAX_ACTIONS = 3
    private const val MAX_LINE = 512 * 1024

    override val id = "notifications"
    override val permission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.POST_NOTIFICATIONS else null

    /** The machine whose desktop is on screen (set by DesktopActivity), if any. */
    @Volatile var visibleMachine: String? = null

    /** Where to tell each running machine of notifications dismissed on the phone. */
    private val machines = ConcurrentHashMap<String, Machine>()

    private val receiverRegistered = AtomicBoolean(false)

    private class Machine(val id: String, val report: HardwareReport.Part) {
        @Volatile var out: OutputStream? = null
        /** The machine's notifications on the phone. */
        val shown: MutableSet<Int> = ConcurrentHashMap.newKeySet()
    }

    override fun open(machine: MachineServiceContext): MachineService = object : MachineService {
        private val app = machine.context
        private val state = Machine(machine.id, machine.report.part(id))
        private var server: java.io.Closeable? = null

        override fun started() {
            channels(app)
            registerReceiver(app)
            val manager = app.getSystemService(NotificationManager::class.java)
            state.report.change {
                backend = "android"
                fallback = when {
                    !manager.areNotificationsEnabled() -> "notifications are turned off for Virtola"
                    else -> null
                }
                measured.put("notifications_enabled", manager.areNotificationsEnabled())
                listOf(
                    "shown", "not_shown_desktop_visible", "dismissed_on_phone", "tapped_on_phone",
                    "actions_on_phone", "closed_on_desktop",
                )
                    .forEach { runtime.put(it, 0) }
            }
            machines[machine.id] = state
            server = serve(app, File(machine.rootfs, SOCKET), state)
        }

        override fun close() {
            server?.close()
            machines.remove(machine.id, state)
            // What the machine showed is gone with it.
            val manager = app.getSystemService(NotificationManager::class.java)
            for (n in state.shown) manager.cancel(tag(machine.id), n)
            state.shown.clear()
        }
    }

    private fun tag(machineId: String) = "machine:$machineId"

    private fun channels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Notifications from machines", NotificationManager.IMPORTANCE_DEFAULT),
        )
        manager.createNotificationChannel(
            NotificationChannel(URGENT_CHANNEL, "Urgent notifications from machines", NotificationManager.IMPORTANCE_HIGH),
        )
    }

    /**
     * Swiped away or a button pressed on the phone: the machine passes it on
     * to the program (and closes the notification on the desktop).
     */
    private fun registerReceiver(context: Context) {
        if (!receiverRegistered.compareAndSet(false, true)) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                val machine = machines[intent.getStringExtra(EXTRA_MACHINE) ?: return] ?: return
                val n = intent.getIntExtra(EXTRA_ID, 0)
                if (intent.action == ACTION_INVOKED) {
                    val key = intent.getStringExtra(EXTRA_KEY) ?: return
                    machine.report.change { count(this, "actions_on_phone") }
                    // It stays on the phone until the machine closes it (a
                    // resident one stays open after its buttons).
                    write(machine, JSONObject().put("op", "action").put("id", n).put("key", key))
                    return
                }
                machine.shown.remove(n)
                machine.report.change { count(this, "dismissed_on_phone") }
                write(machine, JSONObject().put("op", "dismissed").put("id", n))
            }
        }
        val filter = IntentFilter(ACTION_DISMISSED).apply { addAction(ACTION_INVOKED) }
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(receiver, filter)
        }
    }

    /** DesktopActivity opened from a notification: it was tapped (its default action). */
    fun tapped(intent: Intent) {
        val machine = machines[intent.getStringExtra(EXTRA_NOTIFICATION_MACHINE) ?: return] ?: return
        val n = intent.getIntExtra(EXTRA_NOTIFICATION, 0)
        // Once: the intent stays the activity's.
        intent.removeExtra(EXTRA_NOTIFICATION_MACHINE)
        if (n == 0) return
        machine.shown.remove(n)
        machine.report.change { count(this, "tapped_on_phone") }
        write(machine, JSONObject().put("op", "clicked").put("id", n))
    }

    private fun count(part: HardwareReport.Part, key: String) {
        part.runtime.put(key, part.runtime.optInt(key) + 1)
    }

    private fun write(machine: Machine, message: JSONObject) {
        val out = machine.out ?: return
        runCatching { synchronized(out) { out.write((message.toString() + "\n").toByteArray()) } }
    }

    /** Takes the machine's notifications until the result is closed. */
    private fun serve(context: Context, file: File, machine: Machine): java.io.Closeable {
        file.delete()
        val listener = LocalSocket(LocalSocket.SOCKET_STREAM)
        listener.bind(LocalSocketAddress(file.path, LocalSocketAddress.Namespace.FILESYSTEM))
        val server = LocalServerSocket(listener.fileDescriptor)
        val open = AtomicBoolean(true)
        Thread {
            while (open.get()) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                // One mirror per desktop session; a new one (a new login) takes over.
                Thread {
                    runCatching { client.use { read(context, it, machine) } }
                        .onFailure { Log.d(TAG, "Notification mirror ended: ${it.message}") }
                }.apply { name = "notify-client"; isDaemon = true }.start()
            }
        }.apply { name = "notify-${machine.id}"; isDaemon = true }.start()
        return java.io.Closeable {
            open.set(false)
            runCatching { Os.shutdown(listener.fileDescriptor, OsConstants.SHUT_RDWR) }
            runCatching { listener.close() }
            file.delete()
        }
    }

    private fun read(context: Context, client: LocalSocket, machine: Machine) {
        val out = client.outputStream
        machine.out = out
        val input = client.inputStream.buffered()
        val line = java.io.ByteArrayOutputStream()
        while (true) {
            val c = input.read()
            if (c < 0) break
            if (c != '\n'.code) {
                if (line.size() < MAX_LINE) line.write(c)
                continue
            }
            val message = runCatching { JSONObject(line.toString(Charsets.UTF_8.name())) }.getOrNull()
            line.reset()
            if (message != null) handle(context, machine, message)
        }
        if (machine.out === out) machine.out = null
    }

    private fun handle(context: Context, machine: Machine, message: JSONObject) {
        val manager = context.getSystemService(NotificationManager::class.java)
        val n = message.optInt("id")
        if (n == 0 && message.optString("op") != "hello") return
        when (message.optString("op")) {
            "hello" -> machine.report.change { measured.put("mode", message.optString("mode")) }
            "show" -> {
                if (visibleMachine == machine.id) {
                    machine.report.change { count(this, "not_shown_desktop_visible") }
                    return
                }
                manager.notify(tag(machine.id), n, build(context, machine, n, message))
                machine.shown += n
                machine.report.change { count(this, "shown") }
            }
            "close" -> if (machine.shown.remove(n)) {
                manager.cancel(tag(machine.id), n)
                machine.report.change { count(this, "closed_on_desktop") }
            }
        }
    }

    private fun build(context: Context, machine: Machine, n: Int, message: JSONObject): Notification {
        val active = Virtola.runner(context).active().firstOrNull { it.id == machine.id }
        val name = active?.name ?: machine.id
        val urgent = message.optInt("urgency", 1) >= 2
        // One request code per machine and notification, so the intents stay apart.
        val code = (machine.id.hashCode() * 31 + n) and 0x7fffffff
        val dismissed = PendingIntent.getBroadcast(
            context, code,
            Intent(ACTION_DISMISSED).setPackage(context.packageName)
                .putExtra(EXTRA_MACHINE, machine.id).putExtra(EXTRA_ID, n),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val open = active?.let {
            PendingIntent.getActivity(
                context, code,
                DesktopActivity.intent(context, it)
                    .putExtra(EXTRA_NOTIFICATION_MACHINE, machine.id).putExtra(EXTRA_NOTIFICATION, n),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        }
        val actions = message.optJSONArray("actions")
        val buttons = (0 until (actions?.length() ?: 0)).mapNotNull { i ->
            val pair = actions?.optJSONArray(i) ?: return@mapNotNull null
            val key = pair.optString(0).takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val label = pair.optString(1).ifBlank { key }
            val intent = PendingIntent.getBroadcast(
                // One request code per button too.
                context, (code * 31 + i + 1) and 0x7fffffff,
                Intent(ACTION_INVOKED).setPackage(context.packageName)
                    .putExtra(EXTRA_MACHINE, machine.id).putExtra(EXTRA_ID, n).putExtra(EXTRA_KEY, key),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            Notification.Action.Builder(null, label, intent).build()
        }.take(MAX_ACTIONS)
        val summary = message.optString("summary")
        // Bodies may carry the simple markup of the notification spec (b, i, u, a, img).
        val body = Html.fromHtml(message.optString("body"), Html.FROM_HTML_MODE_COMPACT).toString().trim()
        val app = message.optString("app").takeIf { it.isNotBlank() }
        val picture = message.optString("icon").takeIf { it.isNotEmpty() && it != "null" }?.let {
            runCatching { Base64.decode(it, Base64.DEFAULT).let { png -> Icon.createWithData(png, 0, png.size) } }.getOrNull()
        }
        // On the lock screen only that there is one: the machine's name.
        val public = Notification.Builder(context, if (urgent) URGENT_CHANNEL else CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(name)
            .setContentText("New notification")
            .build()
        return Notification.Builder(context, if (urgent) URGENT_CHANNEL else CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(summary.ifBlank { app ?: name })
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setSubText(listOfNotNull(app, name).joinToString(" · "))
            .setDeleteIntent(dismissed)
            .apply { open?.let(::setContentIntent) }
            .apply { picture?.let(::setLargeIcon) }
            .apply { buttons.forEach(::addAction) }
            .setAutoCancel(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(public)
            .build()
    }
}
