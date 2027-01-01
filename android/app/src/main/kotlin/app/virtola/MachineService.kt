package app.virtola

import android.content.Context
import android.content.pm.PackageManager
import java.io.Closeable
import java.io.File

/**
 * The Android side of something a machine gets from the phone (its GPU,
 * camera, sound, ...), for one running machine. Each speaks to the machine
 * the way Linux programs expect (a device file, a driver, a D-Bus service),
 * so what they share is only how they start and stop:
 *
 * 1. [MachineServiceType.open], before the machine boots: [binds] to show it;
 * 2. [boot], right before it boots, once it is known how (the X server);
 *    returns environment for its boot script;
 * 3. [started], once its processes run;
 * 4. [close], when it stops, or when its start fails at any step, in the
 *    reverse order of opening.
 *
 * What a service finds and does goes into its part of the machine's
 * HardwareReport (the part named by its type's id).
 */
interface MachineService : Closeable {
    /** Folders the machine needs to see. */
    val binds: List<ContainerRuntime.Bind> get() = emptyList()

    /** Environment for the machine's boot script, booting as [boot] says. */
    fun boot(boot: Boot): Map<String, String> = emptyMap()

    fun started() {}

    override fun close() {}

    /** How the machine boots. */
    class Boot(
        /** Whether its X server (the app's) takes GPU buffers. */
        val dri3: Boolean,
        /** The GPU's backend (HardwareReport, part "gpu"). */
        val gpu: String,
    )
}

/** A kind of service; [open] makes one for each machine that starts. */
interface MachineServiceType {
    /** Its name, and that of its part of the hardware report. */
    val id: String

    /** The Android permission it needs (asked for when the machine first uses it); null if none. */
    val permission: String? get() = null

    /** The foreground service type that lets it work while Virtola is in the background. */
    val foregroundType: Int get() = 0

    /** The service for [machine]; null if the machine goes without (its report part says why). */
    fun open(machine: MachineServiceContext): MachineService?
}

/** What a service knows of the machine it serves. */
class MachineServiceContext(
    /** The application context. */
    val context: Context,
    val id: String,
    val rootfs: File,
    val report: HardwareReport,
    /** Whether the machine may use the GPU (its setting). */
    val useGpu: Boolean,
)

/** Every service a machine gets, in the order they start. */
object MachineServices {
    val types: List<MachineServiceType> = listOf(
        BatteryBridge, NetworkBridge, SerialBridge, GpuBridge,
        FileTransfer, NotificationBridge, LocationBridge, BluetoothBridge, CameraBridge, VideoBridge, UsbBridge,
        GamepadBridge,
        AudioBridge,
    )

    /**
     * Asks the user for a permission; set by the visible desktop, since only
     * an activity can ask. Called on background threads.
     */
    @Volatile var askFor: ((String) -> Unit)? = null

    fun hasPermission(context: Context, permission: String) =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    /** The foreground service types of the services whose permission is granted. */
    fun foregroundTypes(context: Context): Int = types
        .filter { type -> type.foregroundType != 0 && type.permission?.let { hasPermission(context, it) } != false }
        .fold(0) { types, type -> types or type.foregroundType }
}
