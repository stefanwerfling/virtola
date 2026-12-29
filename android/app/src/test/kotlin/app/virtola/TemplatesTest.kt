package app.virtola

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Which template a machine's folder records. */
class TemplatesTest {

    private fun machineDir(): File = Files.createTempDirectory("machine").toFile().apply { deleteOnExit() }

    @Test
    fun machinesFromBeforeTemplatesAreMint() {
        val dir = machineDir()
        assertFalse(Templates.hasRecord(dir))
        assertEquals("mint", Templates.recorded(dir))
    }

    @Test
    fun recordsAndReadsTheTemplate() {
        val dir = machineDir()
        Templates.record(dir, "debian-minimal")
        assertTrue(Templates.hasRecord(dir))
        assertEquals("debian-minimal", Templates.recorded(dir))
    }

    @Test
    fun aDamagedRecordFallsBackToMint() {
        val dir = machineDir()
        File(dir, "template").writeText("../../etc\n")
        assertEquals("mint", Templates.recorded(dir))
    }

    @Test
    fun refusesIdsThatAreNoName() {
        for (id in listOf("", "Mint", "../x", "a/b", "-x", "x".repeat(33))) {
            assertThrows(IllegalArgumentException::class.java) { Templates.validateId(id) }
        }
        Templates.validateId("debian-minimal")
    }

    @Test
    fun mintIsBuiltInWithTheSetupVersion() {
        val mint = Templates.builtIn.single { it.id == Templates.DEFAULT }
        assertTrue(mint.builtIn)
        assertEquals(MachineInstaller.SETUP_VERSION, mint.version)
        assertEquals("debian/trixie", mint.baseImage)
    }

    private fun entry(version: String) = CatalogEntry(
        id = "debian-minimal", version = version, name = "Debian (XFCE)", description = "Lean",
        baseImage = "debian/trixie", script = RemoteFile("https://example.org/s.sh", "b".repeat(64), 3), image = null,
    )

    @Test
    fun storesADownloadedTemplateAndReplacesItsOlderVersion() {
        val root = machineDir()
        Templates.install(root, entry("1"), "v1".toByteArray())
        Templates.install(root, entry("2"), "v2".toByteArray())
        val t = Templates.downloadedIn(root).single()
        assertEquals("debian-minimal", t.id)
        assertEquals("2", t.version)
        assertFalse(t.builtIn)
        assertEquals(listOf("debian-minimal"), root.list()!!.toList())
        assertEquals("v2", File(root, "debian-minimal/provision.sh").readText())
    }

    @Test
    fun skipsBrokenFolders() {
        val root = machineDir()
        File(root, "half").mkdirs()
        File(root, "half/template.json").writeText("{")
        File(root, "Not-An-Id").mkdirs()
        Templates.install(root, entry("1"), "v1".toByteArray())
        assertEquals(listOf("debian-minimal"), Templates.downloadedIn(root).map { it.id })
    }
}

