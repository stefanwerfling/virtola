package app.virtola

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Build
import android.os.HandlerThread
import android.system.Os
import android.system.OsConstants
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Tells a machine where the phone is. location-bridge.py in the machine
 * stands in for GeoClue (what Firefox, the desktop portal and the night
 * light ask); while a program there wants the location, it connects to a
 * Unix socket in the machine's /tmp and says how exactly (protocol in
 * location-bridge.py), and this sends each location the phone gets until
 * the connection closes. The phone looks for its location only then.
 *
 * Android asks the user once whether Virtola may know the location, and
 * whether exactly or only roughly; a rough one is all the machine gets then.
 */
object LocationBridge : MachineServiceType {
    private const val TAG = "VirtolaLocation"

    /** Relative to the root filesystem (SOCKET in location-bridge.py). */
    private const val SOCKET = "tmp/virtola-location.sock"
    private const val PERMISSION_WAIT_MS = 25_000L
    /** GClueAccuracyLevel: up to this, the network's location will do. */
    private const val NEIGHBORHOOD = 5
    private const val EXACT_INTERVAL_MS = 1_000L
    private const val ROUGH_INTERVAL_MS = 30_000L
    private const val MAX_LINE = 4096

    override val id = "location"
    /** Android lets the user grant this one alone (approximate location). */
    override val permission = Manifest.permission.ACCESS_COARSE_LOCATION
    override val foregroundType =
        if (Build.VERSION.SDK_INT >= 29) android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0

    /** What to ask the user for: both, so that Android offers exact or approximate. */
    val permissions = arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)

    override fun open(machine: MachineServiceContext): MachineService = object : MachineService {
        private val part = machine.report.part(id)
        private var server: Closeable? = null

        override fun started() {
            part.change {
                backend = "android"
                fallback = null
                measured.put("providers", JSONArray(manager(machine.context).allProviders))
                measured.put("location_enabled", enabled(machine.context))
                listOf("requests", "refused", "locations").forEach { runtime.put(it, 0) }
                runtime.put("apps", JSONArray())
            }
            server = serve(machine.context, machine.id, File(machine.rootfs, SOCKET), part)
        }

        override fun close() {
            server?.close()
        }
    }

    private fun manager(context: Context) = context.getSystemService(LocationManager::class.java)

    private fun enabled(context: Context) =
        if (Build.VERSION.SDK_INT >= 28) manager(context).isLocationEnabled else true

    private fun fine(context: Context) = MachineServices.hasPermission(context, Manifest.permission.ACCESS_FINE_LOCATION)

    private fun serve(context: Context, machineId: String, file: File, part: HardwareReport.Part): Closeable {
        file.delete()
        val listener = LocalSocket(LocalSocket.SOCKET_STREAM)
        listener.bind(LocalSocketAddress(file.path, LocalSocketAddress.Namespace.FILESYSTEM))
        val server = LocalServerSocket(listener.fileDescriptor)
        val open = AtomicBoolean(true)
        Thread {
            while (open.get()) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                Thread {
                    runCatching { client.use { serveClient(context, it, part) } }
                        .onFailure { Log.d(TAG, "Location client ended: ${it.message}") }
                }.apply { name = "location-client"; isDaemon = true }.start()
            }
        }.apply { name = "location-$machineId"; isDaemon = true }.start()
        return Closeable {
            open.set(false)
            runCatching { Os.shutdown(listener.fileDescriptor, OsConstants.SHUT_RDWR) }
            runCatching { listener.close() }
            file.delete()
        }
    }

    /** One connection: locations as asked, until it closes. */
    private fun serveClient(context: Context, client: LocalSocket, part: HardwareReport.Part) {
        val out = client.outputStream
        val input = client.inputStream.buffered()
        var updates: Updates? = null
        try {
            val line = StringBuilder()
            while (true) {
                val c = input.read()
                if (c < 0) break
                if (c != '\n'.code) {
                    if (line.length < MAX_LINE) line.append(c.toChar())
                    continue
                }
                val request = runCatching { JSONObject(line.toString()) }.getOrNull()
                line.setLength(0)
                if (request?.optString("op") != "start") continue
                val apps = request.optJSONArray("apps") ?: JSONArray()
                part.change {
                    count(this, "requests")
                    val known = runtime.optJSONArray("apps") ?: JSONArray()
                    val names = (0 until known.length()).map { known.optString(it) }.toMutableSet()
                    (0 until apps.length()).forEach { names += apps.optString(it) }
                    runtime.put("apps", JSONArray(names.sorted()))
                }
                if (!awaitPermission(context)) {
                    part.change {
                        count(this, "refused")
                        fallback = "Virtola may not know the location"
                    }
                    continue
                }
                updates?.close()
                updates = Updates(context, request.optInt("accuracy", 8), out, part)
            }
        } finally {
            updates?.close()
        }
    }

    private fun awaitPermission(context: Context): Boolean {
        if (MachineServices.hasPermission(context, permission)) return true
        MachineServices.askFor?.invoke(permission)
        val end = System.currentTimeMillis() + PERMISSION_WAIT_MS
        while (System.currentTimeMillis() < end) {
            Thread.sleep(250)
            if (MachineServices.hasPermission(context, permission)) {
                ContainerService.allowDevices(context)
                return true
            }
        }
        return false
    }

    private fun count(part: HardwareReport.Part, key: String) {
        part.runtime.put(key, part.runtime.optInt(key) + 1)
    }

    /** The phone's locations, sent to [out] while open. */
    @SuppressLint("MissingPermission") // checked by awaitPermission
    private class Updates(
        context: Context,
        accuracy: Int,
        private val out: OutputStream,
        private val part: HardwareReport.Part,
    ) : Closeable, LocationListener {
        private val manager = manager(context)
        private val thread = HandlerThread("location-updates").apply { start() }

        init {
            val exact = accuracy > NEIGHBORHOOD && fine(context)
            val providers = manager.getProviders(true)
            val use = buildList {
                if (Build.VERSION.SDK_INT >= 31 && LocationManager.FUSED_PROVIDER in providers) {
                    add(LocationManager.FUSED_PROVIDER)
                } else {
                    if (exact && LocationManager.GPS_PROVIDER in providers) add(LocationManager.GPS_PROVIDER)
                    if (LocationManager.NETWORK_PROVIDER in providers) add(LocationManager.NETWORK_PROVIDER)
                }
            }
            part.change {
                measured.put("location_enabled", enabled(context))
                measured.put("exact", fine(context))
                runtime.put("providers_used", JSONArray(use))
                fallback = when {
                    !enabled(context) -> "location is turned off on the phone"
                    use.isEmpty() -> "no location provider"
                    !fine(context) -> "approximate location only"
                    else -> null
                }
            }
            // What the phone knows already, so the program need not wait.
            use.mapNotNull { runCatching { manager.getLastKnownLocation(it) }.getOrNull() }
                .maxByOrNull { it.time }?.let(::onLocationChanged)
            val interval = if (exact) EXACT_INTERVAL_MS else ROUGH_INTERVAL_MS
            use.forEach { manager.requestLocationUpdates(it, interval, 0f, this, thread.looper) }
        }

        override fun onLocationChanged(location: Location) {
            val fix = JSONObject()
                .put("lat", location.latitude)
                .put("lon", location.longitude)
                .put("accuracy", if (location.hasAccuracy()) location.accuracy.toDouble() else 0.0)
                .put("time", location.time / 1000.0)
            if (location.hasAltitude()) fix.put("altitude", location.altitude)
            if (location.hasSpeed()) fix.put("speed", location.speed.toDouble())
            if (location.hasBearing()) fix.put("heading", location.bearing.toDouble())
            runCatching { synchronized(out) { out.write((fix.toString() + "\n").toByteArray()) } }
            part.change { count(this, "locations") }
        }

        // Before API 30 these are abstract.
        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}

        override fun close() {
            runCatching { manager.removeUpdates(this) }
            thread.quitSafely()
        }
    }
}
