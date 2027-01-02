package app.virtola

import android.content.Context
import android.os.Build
import android.os.StatFs
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * What the phone is, told to machines the way a PC's kernel tells it:
 * DMI (/sys/class/dmi/id: maker, model, firmware), the GPU as a PCI device
 * with its DRM card and udev entry, a disk in /sys/block, and the SoC in
 * /proc/cpuinfo. Android hides all of this from apps, so system information
 * tools (Mint's System Information, inxi, lspci, lsblk) found nothing.
 *
 * The files are made from what Android tells apps, once per app start, in
 * the app's files; every machine sees the same (it is the same phone).
 * Only what Android shares is used: no serial numbers or IDs.
 *
 * libudev only takes devices from a real sysfs, unless
 * SYSTEMD_DEVICE_VERIFY_SYSFS=0 (systemd's switch for test sysfs trees);
 * [ENV] has it, and the machines get it.
 */
object SystemInfo {
    private const val TAG = "VirtolaSystemInfo"

    /** For machines' environment: let libudev read the devices here. */
    val ENV = mapOf("SYSTEMD_DEVICE_VERIFY_SYSFS" to "0")

    /** The GPU's place on the PCI bus. */
    private const val GPU_SLOT = "0000:00:00.0"

    /** Qualcomm's PCI vendor ID (also Turnip's Vulkan vendor ID). */
    private const val QUALCOMM_PCI = 0x5143

    /** The disk's device number (major 254: virtio block, as in a virtual machine). */
    private const val DISK = "vda"
    private const val DISK_MAJOR = 254

    /** Android's own sysfs folders that apps may read, kept visible under ours. */
    private val ANDROID_CLASSES = listOf("thermal", "kgsl")

    @Volatile
    private var prepared: File? = null

    /** The GPU's name and PCI device ID (adreno()); null without an Adreno. */
    private val gpu: Pair<String, Int>? by lazy {
        runCatching { File("/sys/class/kgsl/kgsl-3d0/gpu_model").readText().trim() }.getOrNull()?.let { adreno(it) }
    }

    /** Where the files are, made on first use. */
    private fun dir(context: Context): File {
        prepared?.let { return it }
        synchronized(this) {
            prepared?.let { return it }
            val dir = File(context.filesDir, "system")
            runCatching { write(context, dir) }.onFailure { Log.w(TAG, "Cannot write the system information", it) }
            prepared = dir
            return dir
        }
    }

    /** What a machine needs to see; in this order, after /sys and /proc. */
    fun binds(context: Context): List<ContainerRuntime.Bind> {
        val dir = dir(context)
        fun bind(host: File, guest: String) = ContainerRuntime.Bind(host.path, guest)
        return listOf(
            // Android lets apps list neither /sys/bus nor /sys/class, and
            // libudev finds devices by listing them.
            bind(File(dir, "bus"), "/sys/bus"),
            bind(File(dir, "class"), "/sys/class"),
        ) + ANDROID_CLASSES.map { ContainerRuntime.Bind("/sys/class/$it", "/sys/class/$it") } + listOf(
            bind(File(dir, "class/dmi/id"), "/sys/devices/virtual/dmi/id"),
            bind(File(dir, "block"), "/sys/block"),
            bind(File(dir, "dev-block"), "/sys/dev/block"),
            bind(File(dir, "udev"), "/run/udev"),
            bind(File(dir, "cpuinfo"), "/proc/cpuinfo"),
            bind(File(dir, "partitions"), "/proc/partitions"),
        )
    }

    /**
     * What [machineId] needs to see of its own: its PCI ID list with the
     * GPU's name, which libpci (lspci) reads from pci.ids.gz before
     * pci.ids. No package owns that file, so the machine's own pci.ids
     * stays as Debian ships it; the copy follows it at the next start.
     */
    fun machineBinds(context: Context, machineId: String, rootfs: File): List<ContainerRuntime.Bind> {
        val (name, device) = gpu ?: return emptyList()
        val source = File(rootfs, "usr/share/misc/pci.ids")
        // A pci.ids.gz of the machine's own is left alone (and used).
        if (!source.isFile || File(rootfs, "usr/share/misc/pci.ids.gz").exists()) return emptyList()
        val copy = File(context.filesDir, "machines/$machineId/system/pci.ids")
        return runCatching {
            synchronized(this) {
                val line = "\t%04x  %s".format(device, name)
                val key = File(copy.path + ".key")
                val wanted = "${source.length()} ${source.lastModified()} $line"
                if (!copy.isFile || runCatching { key.readText() }.getOrNull() != wanted) {
                    copy.parentFile?.mkdirs()
                    val temporary = File(copy.path + ".tmp")
                    temporary.writeText(pciIds(source.readText(), QUALCOMM_PCI, line))
                    if (!temporary.renameTo(copy)) throw java.io.IOException("cannot replace ${copy.path}")
                    key.writeText(wanted)
                }
            }
            listOf(ContainerRuntime.Bind(copy.path, "/usr/share/misc/pci.ids.gz"))
        }.onFailure { Log.w(TAG, "Cannot write the PCI ID list of $machineId", it) }.getOrDefault(emptyList())
    }

    /**
     * pci.ids [text] with device [line] first under [vendor]; the vendor
     * line is added if missing.
     */
    internal fun pciIds(text: String, vendor: Int, line: String): String {
        val lines = text.lines().toMutableList()
        val prefix = "%04x  ".format(vendor)
        val at = lines.indexOfFirst { it.startsWith(prefix) }
        if (at >= 0) {
            lines.add(at + 1, line)
        } else {
            if (lines.lastOrNull() == "") lines.removeAt(lines.size - 1)
            lines += listOf("%04x  Qualcomm Inc".format(vendor), line, "")
        }
        return lines.joinToString("\n")
    }

    private fun write(context: Context, dir: File) {
        val tree = Tree(dir)
        tree.dir("bus/usb/devices") // UsbBridge shows its devices here
        tree.dir("bus/pci/devices")
        tree.dir("bus/pci/drivers")
        ANDROID_CLASSES.forEach { tree.dir("class/$it") }
        dmi(context, tree)
        gpu(tree)
        disk(context, tree)
        cpuinfo(tree)
    }

    /** /sys/class/dmi/id: the phone as maker and model, its bootloader as firmware. */
    private fun dmi(context: Context, tree: Tree) {
        val maker = Build.MANUFACTURER.replaceFirstChar { it.titlecase(Locale.ROOT) }
        val fields = linkedMapOf(
            "sys_vendor" to maker,
            "product_name" to Build.MODEL,
            "chassis_vendor" to maker,
            "chassis_type" to chassisType(context).toString(),
            "board_vendor" to socMaker(),
            "board_name" to socModel(),
            "board_version" to Build.BOARD,
            "bios_vendor" to maker,
            "bios_version" to Build.BOOTLOADER,
            "bios_date" to SimpleDateFormat("MM/dd/yyyy", Locale.ROOT)
                .apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(Build.TIME)),
            // Firmware release as major.minor, as the kernel shows it: Android's.
            "bios_release" to Build.VERSION.RELEASE.split('.').let { "${it[0]}.${it.getOrElse(1) { "0" }}" },
        )
        fields.forEach { (name, value) ->
            val clean = value.trim()
            if (clean.isNotEmpty() && clean != Build.UNKNOWN) tree.file("class/dmi/id/$name", clean)
        }
    }

    /** SMBIOS chassis type: 11 hand held, 30 tablet. */
    private fun chassisType(context: Context): Int =
        if (context.resources.configuration.smallestScreenWidthDp >= 600) 30 else 11

    private fun socMaker(): String {
        val maker = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MANUFACTURER else ""
        // Qualcomm's SoCs say "QTI" (Qualcomm Technologies, Inc.).
        return if (maker == "QTI") "Qualcomm" else maker
    }

    private fun socModel(): String =
        if (Build.VERSION.SDK_INT >= 31 && Build.SOC_MODEL != Build.UNKNOWN) Build.SOC_MODEL else Build.HARDWARE

    /**
     * An Adreno GPU (KGSL) as a PCI display controller, with a DRM card and
     * a udev entry naming it, as tools for PC GPUs look for it. Phones
     * without KGSL show no GPU.
     */
    private fun gpu(tree: Tree) {
        val gpu = gpu
        if (gpu == null) {
            tree.remove("bus/pci/devices/$GPU_SLOT")
            tree.remove("class/drm/card0")
            tree.remove("udev/data/+pci:$GPU_SLOT")
            return
        }
        val (name, device) = gpu
        val vendor = QUALCOMM_PCI
        val ids = "%04x:%04x".format(vendor, device)
        val modalias = "pci:v%08Xd%08Xsv%08Xsd%08Xbc03sc80i00".format(vendor, device, vendor, device)
        val path = "bus/pci/devices/$GPU_SLOT"
        tree.file("$path/vendor", "0x%04x".format(vendor))
        tree.file("$path/device", "0x%04x".format(device))
        tree.file("$path/subsystem_vendor", "0x%04x".format(vendor))
        tree.file("$path/subsystem_device", "0x%04x".format(device))
        tree.file("$path/class", "0x038000") // display controller
        tree.file("$path/revision", "0x00")
        tree.file("$path/irq", "0")
        tree.file("$path/numa_node", "-1")
        tree.file("$path/enable", "1")
        tree.file("$path/boot_vga", "1")
        tree.file("$path/power/runtime_status", "active")
        tree.file("$path/modalias", modalias)
        // No memory or I/O ranges: 6 BARs, the ROM and 6 bridge windows.
        tree.file("$path/resource", List(13) { "0x0000000000000000 0x0000000000000000 0x0000000000000000" }.joinToString("\n"))
        tree.file(
            "$path/uevent",
            "DRIVER=kgsl\nPCI_CLASS=38000\nPCI_ID=${ids.uppercase()}\nPCI_SUBSYS_ID=${ids.uppercase()}\n" +
                "PCI_SLOT_NAME=$GPU_SLOT\nMODALIAS=$modalias",
        )
        tree.bytes("$path/config", configSpace(vendor, device))
        tree.dir("bus/pci/drivers/kgsl")
        tree.link("$path/subsystem", "../../../bus/pci")
        tree.link("$path/driver", "../../../bus/pci/drivers/kgsl")
        tree.link("class/drm/card0/device", "/sys/$path")
        tree.file(
            "udev/data/+pci:$GPU_SLOT",
            "I:1\nE:ID_PCI_CLASS_FROM_DATABASE=Display controller\n" +
                "E:ID_VENDOR_FROM_DATABASE=Qualcomm\nE:ID_MODEL_FROM_DATABASE=$name",
        )
    }

    /**
     * The name and PCI device ID for KGSL's GPU model: "Adreno740v2" is
     * "Adreno 740v2", device 0x0740. Null if it is not an Adreno.
     */
    internal fun adreno(model: String): Pair<String, Int>? {
        val match = Regex("""^Adreno(\d+)(.*)$""").find(model) ?: return null
        val number = match.groupValues[1]
        return "Adreno $number${match.groupValues[2]}" to number.takeLast(4).toInt(16)
    }

    /** A PCI configuration header (type 0) for a display controller without capabilities. */
    internal fun configSpace(vendor: Int, device: Int): ByteArray {
        val config = ByteArray(256)
        fun u16(offset: Int, value: Int) {
            config[offset] = (value and 0xff).toByte()
            config[offset + 1] = (value shr 8 and 0xff).toByte()
        }
        u16(0x00, vendor)
        u16(0x02, device)
        u16(0x04, 0x0006) // memory space, bus master
        config[0x0a] = 0x80.toByte() // subclass: other display controller
        config[0x0b] = 0x03 // class: display
        u16(0x2c, vendor)
        u16(0x2e, device)
        return config
    }

    /** One disk the size of the phone's storage, which machines live on. */
    private fun disk(context: Context, tree: Tree) {
        val bytes = runCatching { StatFs(context.filesDir.path).totalBytes }.getOrDefault(0L)
        val dev = "$DISK_MAJOR:0"
        val path = "block/$DISK"
        tree.file("$path/size", (bytes / 512).toString())
        tree.file("$path/dev", dev)
        tree.file("$path/removable", "0")
        tree.file("$path/ro", "0")
        tree.file("$path/queue/rotational", "0")
        tree.file("$path/uevent", "MAJOR=$DISK_MAJOR\nMINOR=0\nDEVNAME=$DISK\nDEVTYPE=disk")
        tree.link("dev-block/$dev", "/sys/$path")
        tree.file("partitions", "major minor  #blocks  name\n\n %4d %7d %10d %s".format(DISK_MAJOR, 0, bytes / 1024, DISK))
    }

    /**
     * Android's /proc/cpuinfo with the SoC added as "Hardware", as arm64
     * kernels used to show it; tools look for a CPU name there.
     */
    private fun cpuinfo(tree: Tree) {
        val cpuinfo = runCatching { File("/proc/cpuinfo").readText() }.getOrDefault("")
        val soc = listOf(socMaker(), socModel()).filter { it.isNotBlank() }.joinToString(" ")
        tree.file("cpuinfo", cpuinfo.trimEnd() + "\n\nHardware\t: $soc")
    }

    /** Writes files under [root], only those that changed: machines may be reading them. */
    private class Tree(private val root: File) {
        fun dir(path: String) = File(root, path).apply { mkdirs() }

        fun file(path: String, text: String) = bytes(path, (text + "\n").toByteArray())

        fun bytes(path: String, data: ByteArray) {
            val file = File(root, path)
            if (file.isFile && file.readBytes().contentEquals(data)) return
            file.parentFile?.mkdirs()
            val temporary = File(file.path + ".tmp")
            temporary.writeBytes(data)
            if (!temporary.renameTo(file)) throw java.io.IOException("cannot replace ${file.path}")
        }

        fun link(path: String, target: String) {
            val file = File(root, path)
            val current = runCatching { android.system.Os.readlink(file.path) }.getOrNull()
            if (current == target) return
            file.parentFile?.mkdirs()
            file.delete()
            android.system.Os.symlink(target, file.path)
        }

        /** Machines can write here: symlinks are removed, never followed. */
        fun remove(path: String) {
            MachineInstaller.deleteTreeUnder(root, path)
        }
    }
}
