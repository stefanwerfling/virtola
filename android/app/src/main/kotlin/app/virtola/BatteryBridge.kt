package app.virtola

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.system.Os
import android.util.Log
import java.io.File

/**
 * Shows the phone's battery inside machines. Android denies apps access to
 * /sys/class/power_supply, so Virtola keeps its own copy in the same format
 * (a battery and a mains adapter) and machines see it there through a proot
 * bind. UPower reads it like a real battery, so desktop battery applets work.
 */
object BatteryBridge : MachineServiceType {
    override val id = "battery"

    override fun open(machine: MachineServiceContext): MachineService = object : MachineService {
        override val binds = listOf(ContainerRuntime.Bind(directory(machine.context).path, GUEST_PATH))
    }

    private const val TAG = "VirtolaBattery"

    /** Where machines see the files. */
    const val GUEST_PATH = "/sys/class/power_supply"

    @Volatile private var registered = false

    /** The directory to bind at [GUEST_PATH]; kept up to date from now on. */
    fun directory(context: Context): File {
        val app = context.applicationContext
        val dir = File(app.filesDir, "host/power_supply")
        synchronized(this) {
            if (!registered) {
                registered = true
                createDevices(dir)
                // ACTION_BATTERY_CHANGED is sticky: registering returns the current state.
                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(c: Context, intent: Intent) = update(dir, intent)
                }
                app.registerReceiver(receiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                    ?.let { update(dir, it) }
            }
        }
        return dir
    }

    private fun createDevices(dir: File) {
        for (name in listOf("battery", "ac")) {
            val device = File(dir, name)
            device.mkdirs()
            // libudev takes the subsystem from the name this link points to.
            val link = File(device, "subsystem")
            if (!java.nio.file.Files.isSymbolicLink(link.toPath())) {
                link.delete()
                runCatching { Os.symlink(GUEST_PATH, link.path) }
                    .onFailure { Log.w(TAG, "subsystem link", it) }
            }
        }
    }

    private fun update(dir: File, intent: Intent) {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        val capacity = if (level < 0) 0 else (level * 100 / scale).coerceIn(0, 100)
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
        val status = when (intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)) {
            BatteryManager.BATTERY_STATUS_CHARGING -> "Charging"
            BatteryManager.BATTERY_STATUS_DISCHARGING -> "Discharging"
            BatteryManager.BATTERY_STATUS_FULL -> "Full"
            BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "Not charging"
            else -> "Unknown"
        }
        val present = intent.getBooleanExtra(BatteryManager.EXTRA_PRESENT, true)
        // Android reports millivolts, sysfs microvolts.
        val voltageUv = intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0).toLong() * 1000
        val technology = intent.getStringExtra(BatteryManager.EXTRA_TECHNOLOGY) ?: "Li-ion"
        // Tenths of a degree Celsius, like sysfs.
        val temperature = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0)

        writeDevice(
            File(dir, "battery"),
            linkedMapOf(
                "type" to "Battery",
                "present" to if (present) "1" else "0",
                "status" to status,
                "capacity" to capacity.toString(),
                "technology" to technology,
                "voltage_now" to voltageUv.toString(),
                "temp" to temperature.toString(),
                "scope" to "System",
            ),
            "battery",
        )
        writeDevice(
            File(dir, "ac"),
            linkedMapOf("type" to "Mains", "online" to if (plugged) "1" else "0"),
            "ac",
        )
    }

    /** Writes one sysfs-like device: an attribute file each, plus uevent. */
    private fun writeDevice(device: File, attributes: Map<String, String>, name: String) {
        runCatching {
            attributes.forEach { (key, value) -> writeAtomically(File(device, key), value) }
            val uevent = buildString {
                append("POWER_SUPPLY_NAME=$name\n")
                attributes.forEach { (key, value) ->
                    append("POWER_SUPPLY_${key.uppercase()}=$value\n")
                }
            }
            writeAtomically(File(device, "uevent"), uevent.trimEnd())
        }.onFailure { Log.w(TAG, "update $name", it) }
    }

    /** Readers never see a half-written value. */
    private fun writeAtomically(file: File, value: String) {
        val tmp = File(file.parentFile, ".${file.name}.tmp")
        tmp.writeText(value + "\n")
        if (!tmp.renameTo(file)) {
            file.writeText(value + "\n")
            tmp.delete()
        }
    }
}
