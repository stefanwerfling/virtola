package app.virtola

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** How ContainerRuntime runs a command to its end (runProcess), without proot. */
class ContainerRuntimeTest {
    private fun sh(script: String) = ProcessBuilder("/bin/sh", "-c", script).redirectErrorStream(true)

    @Test
    fun finishedCommand() {
        val result = ContainerRuntime.runProcess(sh("echo one; echo two >&2; exit 3"), 10_000)
        assertEquals(3, result.exitCode)
        assertFalse(result.timedOut)
        assertFalse(result.ok)
        assertEquals("exit code 3", result.outcome)
        assertEquals("one\ntwo", result.output)
    }

    @Test
    fun stdinAndLines() {
        val lines = mutableListOf<String>()
        val result = ContainerRuntime.runProcess(
            sh("cat"), 10_000,
            stdin = { it.write("a\nb\n".toByteArray()) },
            onLine = { lines += it },
        )
        assertTrue(result.ok)
        assertEquals(listOf("a", "b"), lines)
    }

    @Test
    fun timeoutIsReportedAndKills() {
        val started = System.currentTimeMillis()
        // exec, so the killed process is the one holding the pipe.
        val result = ContainerRuntime.runProcess(sh("echo started; exec sleep 30"), 300)
        assertTrue(System.currentTimeMillis() - started < 10_000)
        assertTrue(result.timedOut)
        assertFalse(result.ok)
        assertNotEquals(0, result.exitCode)
        assertEquals("timed out", result.outcome)
        assertEquals("started", result.output)
    }

    @Test
    fun timeoutWithStdinNobodyReads() {
        // The writer is stuck on a full pipe until the kill closes it.
        val result = ContainerRuntime.runProcess(
            sh("exec sleep 30"), 300,
            stdin = { out -> val block = ByteArray(1 shl 16); while (true) out.write(block) },
        )
        assertTrue(result.timedOut)
    }
}
