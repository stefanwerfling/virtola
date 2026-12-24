package app.virtola

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.os.Build
import android.telephony.TelephonyManager
import android.util.Log
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Tells machines how the phone is connected (Wi-Fi, mobile, Ethernet), for
 * the desktop's network indicator. NetworkManager cannot run in a machine:
 * Android owns the network interfaces. A stand-in service in the machine
 * reads the state file this bridge keeps up to date.
 */
object NetworkBridge : MachineServiceType {
    override val id = "network"

    override fun open(machine: MachineServiceContext): MachineService {
        File(machine.rootfs, GUEST_PATH.removePrefix("/")).mkdirs()
        return object : MachineService {
            override val binds = listOf(ContainerRuntime.Bind(directory(machine.context).path, GUEST_PATH))
        }
    }

    private const val TAG = "VirtolaNetwork"

    /** Where machines see the state file's folder. */
    const val GUEST_PATH = "/var/lib/virtola/network"
    private const val POLL_SECONDS = 10L

    @Volatile private var started = false
    private var last: String? = null

    /** The directory to bind at [GUEST_PATH]; kept up to date from now on. */
    fun directory(context: Context): File {
        val app = context.applicationContext
        val dir = File(app.filesDir, "host/network").apply { mkdirs() }
        synchronized(this) {
            if (!started) {
                started = true
                val cm = app.getSystemService(ConnectivityManager::class.java)
                runCatching {
                    cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                        override fun onAvailable(network: Network) = update(app, dir)
                        override fun onLost(network: Network) = update(app, dir)
                        override fun onCapabilitiesChanged(n: Network, c: NetworkCapabilities) = update(app, dir)
                        override fun onLinkPropertiesChanged(n: Network, l: LinkProperties) = update(app, dir)
                    })
                }.onFailure { Log.w(TAG, "No network callback", it) }
                // Signal strength changes without a callback: poll it while
                // machines run.
                Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "network-bridge").apply { isDaemon = true } }
                    .scheduleWithFixedDelay({
                        if (Virtola.runner(app).activeCount() > 0) update(app, dir)
                    }, POLL_SECONDS, POLL_SECONDS, TimeUnit.SECONDS)
                update(app, dir)
            }
        }
        return dir
    }

    @Synchronized
    private fun update(context: Context, dir: File) {
        val state = runCatching { state(context) }
            .onFailure { Log.w(TAG, "Could not read the network state", it) }
            .getOrNull() ?: return
        if (state == last) return
        last = state
        runCatching {
            val tmp = File(dir, ".state.tmp")
            tmp.writeText(state)
            if (!tmp.renameTo(File(dir, "state"))) error("rename failed")
        }.onFailure { Log.w(TAG, "Could not write the network state", it) }
    }

    /** key=value lines, read by the machine's NetworkManager stand-in. */
    private fun state(context: Context): String {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val network = cm.activeNetwork
        val caps = network?.let(cm::getNetworkCapabilities)
        val link = network?.let(cm::getLinkProperties)
        val type = when {
            caps == null -> "none"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            else -> "other"
        }
        val signal = when (type) {
            "wifi" -> wifiSignal(caps!!)
            "cellular" -> cellularSignal(context)
            else -> -1
        }
        val validated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        val metered = caps != null && !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        return buildString {
            append("type=$type\n")
            append("interface=${link?.interfaceName.orEmpty()}\n")
            append("signal=$signal\n")
            append("validated=${if (validated) 1 else 0}\n")
            append("metered=${if (metered) 1 else 0}\n")
        }
    }

    /** 0..100 from the RSSI (dBm); -1 if unknown. */
    private fun wifiSignal(caps: NetworkCapabilities): Int {
        var rssi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) caps.signalStrength else Int.MIN_VALUE
        if (rssi == Int.MIN_VALUE && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            rssi = (caps.transportInfo as? WifiInfo)?.rssi ?: Int.MIN_VALUE
        }
        if (rssi == Int.MIN_VALUE || rssi >= 0) return -1
        return ((rssi + 100) * 2).coerceIn(0, 100)
    }

    private fun cellularSignal(context: Context): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return -1
        val level = runCatching {
            context.getSystemService(TelephonyManager::class.java)?.signalStrength?.level
        }.getOrNull() ?: return -1
        return level * 25 // 0..4 bars
    }
}
