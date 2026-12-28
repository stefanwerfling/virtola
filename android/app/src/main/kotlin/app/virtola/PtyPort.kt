package app.virtola

import android.content.Context
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.TimeUnit

/**
 * A serial port of a machine: a pseudo-terminal made by libvirtola-serial.so
 * (native/serial), whose slave [path] is bound into the machine before it
 * starts. Bytes programs there write come to [onData]; the helper's events
 * (OPEN, CLOSE, LINE <baud> <bits> <parity> <stop>) to [onEvent]; what is
 * written to [toMachine] is what programs read. The callbacks run on the
 * port's own threads, once [start] is called.
 */
class PtyPort(
    context: Context,
    private val label: String,
    private val onEvent: (String) -> Unit,
    private val onData: (ByteArray, Int) -> Unit,
) : Closeable {
    private val process: Process = ProcessBuilder(File(context.applicationInfo.nativeLibraryDir, HELPER).path).start()
    private val events = process.errorStream.bufferedReader()

    /** The slave, to bind into the machine. */
    val path: String

    val toMachine: OutputStream = process.outputStream

    init {
        // The first line names the pseudo-terminal.
        val first = runCatching { events.readLine() }.getOrNull().orEmpty()
        if (!first.startsWith("PTY /dev/pts/")) {
            process.destroy()
            throw IOException("helper said: $first")
        }
        path = first.removePrefix("PTY ")
    }

    fun start() {
        Thread {
            runCatching { events.forEachLine(onEvent) }
        }.apply { name = "pty-$label"; isDaemon = true }.start()
        Thread {
            val buf = ByteArray(16384)
            val input = process.inputStream
            while (true) {
                val n = runCatching { input.read(buf) }.getOrDefault(-1)
                if (n < 0) break
                onData(buf, n)
            }
        }.apply { name = "pty-$label-out"; isDaemon = true }.start()
    }

    /** Passes bytes to programs in the machine; false if the port is gone. */
    fun write(bytes: ByteArray, count: Int = bytes.size): Boolean = runCatching {
        synchronized(toMachine) {
            toMachine.write(bytes, 0, count)
            toMachine.flush()
        }
    }.isSuccess

    override fun close() {
        runCatching { toMachine.close() }
        process.destroy()
        if (!process.waitFor(1, TimeUnit.SECONDS)) process.destroyForcibly()
    }

    private companion object {
        const val HELPER = "libvirtola-serial.so"
    }
}
