package app.virtola

import android.content.Context
import java.io.File
import org.tukaani.xz.XZInputStream
import java.util.concurrent.TimeUnit

/**
 * Runs a Linux root filesystem with proot, bundled as lib*.so in the APK so
 * Android extracts it to nativeLibraryDir (the only executable app location).
 */
class ContainerRuntime(private val context: Context) {

    /**
     * How a command ended. [timedOut] means it ran past its time and was
     * killed; [exitCode] is then whatever the kill left, not the command's.
     */
    data class Result(val exitCode: Int, val output: String, val timedOut: Boolean = false) {
        /** Finished in time and succeeded. */
        val ok get() = !timedOut && exitCode == 0

        /** For error messages: "exit code 2" or "timed out". */
        val outcome get() = if (timedOut) "timed out" else "exit code $exitCode"
    }

    private val libDir = File(context.applicationInfo.nativeLibraryDir)
    private val proot = File(libDir, "libproot.so")
    private val loader = File(libDir, "libproot-loader.so")
    private val tmpDir = File(context.cacheDir, "proot-tmp")

    fun rootfsDir(machineId: String) = File(context.filesDir, "machines/$machineId/rootfs")

    /**
     * The machine's /dev/shm. Android has none, but programs like Firefox
     * and PulseAudio create shared memory there.
     */
    fun shmDir(machineId: String) = File(context.filesDir, "machines/$machineId/shm")

    /**
     * Extracts a .tar.xz root filesystem. XZ is decoded here and streamed into
     * tar; proot fakes root so ownership and hardlinks work.
     */
    fun installRootfs(
        machineId: String,
        archive: File,
        onCompressedBytesRead: (Long) -> Unit = {},
    ): Result {
        return unpack(rootfsDir(machineId)) { out ->
            val counted = CountingInputStream(archive.inputStream(), onCompressedBytesRead)
            XZInputStream(counted.buffered()).use { it.copyTo(out) }
        }
    }

    /** Unpacks the tar stream [write] produces into [target], under proot. */
    fun unpack(target: File, write: (java.io.OutputStream) -> Unit): Result {
        target.mkdirs()
        return run(
            listOf(proot.path, "--link2symlink", "-0", "/system/bin/tar", "-C", target.path, "-xf", "-"),
            timeoutMinutes = 60,
            stdin = write,
        )
    }

    /** Runs [command] with /bin/sh -c inside the machine's root filesystem. */
    fun exec(
        machineId: String,
        command: String,
        timeoutMinutes: Long = 5,
        env: Map<String, String> = emptyMap(),
        onLine: (String) -> Unit = {},
    ): Result = run(containerCommand(machineId, command, env), timeoutMinutes, onLine = onLine)

    /**
     * Starts a long-running [command] inside the machine. Output goes to
     * [log]; the caller owns the returned process.
     */
    fun startProcess(
        machineId: String,
        command: String,
        log: File,
        env: Map<String, String> = emptyMap(),
        binds: List<Bind> = emptyList(),
        /** Changes the command line, e.g. to start it on fewer cores (MachineLimits.wrap). */
        wrap: (List<String>) -> List<String> = { it },
    ): Process {
        log.parentFile?.mkdirs()
        return processBuilder(wrap(containerCommand(machineId, command, env, binds)))
            .redirectOutput(ProcessBuilder.Redirect.appendTo(log))
            .start()
            .also { it.outputStream.close() }
    }

    /** Makes the Android path [host] visible at [guest] inside the machine. */
    data class Bind(val host: String, val guest: String)

    /**
     * A shell script that runs the machine's [program] with the script's
     * arguments, for Android programs that call a Linux one.
     */
    fun wrapperScript(machineId: String, program: String, binds: List<Bind> = emptyList()): String {
        val command = containerCommand(
            machineId, "exec $program \"\$@\"", binds = binds, args = listOf(program.substringAfterLast('/')),
        )
        fun quote(s: String) = "'" + s.replace("'", "'\\''") + "'"
        return buildString {
            append("#!/system/bin/sh\n")
            prootEnvironment().forEach { (k, v) -> append("export $k=${quote(v)}\n") }
            append("exec ").append(command.joinToString(" ") { quote(it) }).append(" \"\$@\"\n")
        }
    }

    private fun containerCommand(
        machineId: String,
        command: String,
        env: Map<String, String> = emptyMap(),
        binds: List<Bind> = emptyList(),
        /** For sh -c: \$0 and the first arguments of [command]. */
        args: List<String> = emptyList(),
    ): List<String> {
        MachineInstaller.validateId(machineId)
        val extraBinds = binds.flatMap { listOf("-b", "${it.host}:${it.guest}") }
        // What the phone is, where Linux tools look for it (Android hides
        // it); also a PCI bus, without which libpci ends the program.
        val systemBinds = (SystemInfo.binds(context) + SystemInfo.machineBinds(context, machineId, rootfsDir(machineId)))
            .flatMap { listOf("-b", "${it.host}:${it.guest}") }
        return listOf(
            proot.path,
            "--kill-on-exit",
            "--link2symlink",
            // Ports below 1024 are reserved on Android; binding to one
            // uses a higher port instead, so servers like nginx still start.
            "-p",
            "-0",
            "-r", rootfsDir(machineId).path,
            "-b", "/dev",
            "-b", "/proc",
            "-b", "/sys",
            "-b", "${shmDir(machineId).apply { mkdirs() }.path}:/dev/shm",
            // USB devices shared from Android (see UsbBridge).
            "-b", "${UsbBridge.sysDir(context, machineId).apply { mkdirs() }.path}:${UsbBridge.GUEST_SYS}",
            "-b", "${UsbBridge.devDir(context, machineId).apply { mkdirs() }.path}:${UsbBridge.GUEST_DEV}",
        ) + systemBinds + extraBinds + listOf(
            "-w", "/root",
            "/usr/bin/env", "-i",
            "HOME=/root",
            "LANG=C.UTF-8",
            "TERM=xterm-256color",
            "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
        ) + (SystemInfo.ENV + env).map { (k, v) -> "$k=$v" } + listOf("/bin/sh", "-c", command) + args
    }

    private fun prootEnvironment(): Map<String, String> {
        tmpDir.mkdirs()
        return mapOf(
            "PROOT_LOADER" to loader.path,
            "PROOT_TMP_DIR" to tmpDir.path,
            "LD_LIBRARY_PATH" to libDir.path,
        )
    }

    private fun processBuilder(cmd: List<String>): ProcessBuilder =
        ProcessBuilder(cmd)
            .redirectErrorStream(true)
            .apply { environment().putAll(prootEnvironment()) }

    private fun run(
        cmd: List<String>,
        timeoutMinutes: Long,
        stdin: ((java.io.OutputStream) -> Unit)? = null,
        onLine: (String) -> Unit = {},
    ): Result = runProcess(processBuilder(cmd), TimeUnit.MINUTES.toMillis(timeoutMinutes), stdin, onLine)

    companion object {
        private const val MAX_OUTPUT_LINES = 500

        /**
         * How long the output may still flow once the process is gone. Its
         * pipe normally closes with it (--kill-on-exit ends the guest
         * processes too), but a stray one could keep it open forever.
         */
        private const val OUTPUT_GRACE_MS = 5000L

        /**
         * Runs [builder]'s process to its end, or kills it after [timeoutMillis].
         * Returns only when the process and both stream threads are finished,
         * so nothing of it is left behind.
         */
        internal fun runProcess(
            builder: ProcessBuilder,
            timeoutMillis: Long,
            stdin: ((java.io.OutputStream) -> Unit)? = null,
            onLine: (String) -> Unit = {},
        ): Result {
            val process = builder.start()
            // Only the tail is kept: provisioning prints many megabytes.
            val output = ArrayDeque<String>()
            val reader = Thread {
                // Closing the stream below ends the read with an exception; an
                // uncaught one would take the whole app down.
                runCatching {
                    process.inputStream.bufferedReader().useLines { lines ->
                        lines.forEach {
                            synchronized(output) {
                                output.addLast(it)
                                if (output.size > MAX_OUTPUT_LINES) output.removeFirst()
                            }
                            onLine(it)
                        }
                    }
                }
            }.apply { start() }
            val writer = Thread {
                runCatching { process.outputStream.use { out -> stdin?.invoke(out) } }
            }.apply { start() }

            val timedOut = !process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)
            if (timedOut) {
                process.destroyForcibly()
                // SIGKILL cannot be caught, so this returns; without it
                // exitValue() could throw because the process is still dying.
                process.waitFor()
            }
            // Nobody reads stdin any more: a write still pending fails now,
            // so the writer ends even if it was blocked on a full pipe.
            runCatching { process.outputStream.close() }
            writer.join()
            reader.join(OUTPUT_GRACE_MS)
            if (reader.isAlive) {
                // Android wakes a read blocked on a stream that is closed.
                runCatching { process.inputStream.close() }
                reader.join()
            }
            return Result(process.exitValue(), synchronized(output) { output.joinToString("\n") }, timedOut)
        }
    }
}
