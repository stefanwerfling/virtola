package app.virtola

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Deleting never follows symlinks: a machine can put one anywhere it
 * writes, pointing at the phone's storage. File.deleteRecursively follows
 * them; in a test it once deleted what such a link pointed at on the
 * developer's PC.
 */
class DeleteTreeTest {

    private val dir = Files.createTempDirectory("delete-tree").toFile()

    /** What a link points at, outside the tree being deleted. */
    private val outside = File(dir, "outside").apply {
        mkdirs()
        File(this, "keep").writeText("keep")
    }

    @After
    fun cleanUp() {
        MachineInstaller.deleteTree(dir.toPath())
    }

    private fun link(at: File, target: File) {
        at.parentFile.mkdirs()
        Files.createSymbolicLink(at.toPath(), target.toPath())
    }

    @Test
    fun `deleteTree removes a link to a folder, not the folder`() {
        val tree = File(dir, "tree").apply { mkdirs() }
        link(File(tree, "a/link"), outside)
        link(File(tree, "top"), outside)
        MachineInstaller.deleteTree(tree.toPath())
        assertFalse(tree.exists())
        assertEquals("keep", File(outside, "keep").readText())
    }

    @Test
    fun `deleteTree of a link removes only the link`() {
        val at = File(dir, "link")
        link(at, outside)
        MachineInstaller.deleteTree(at.toPath())
        assertFalse(Files.exists(at.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertEquals("keep", File(outside, "keep").readText())
    }

    @Test
    fun `deleteTreeUnder deletes nothing through a linked folder`() {
        val base = File(dir, "base").apply { mkdirs() }
        link(File(base, "udev"), outside)
        MachineInstaller.deleteTreeUnder(base, "udev/keep")
        assertEquals("keep", File(outside, "keep").readText())
    }

    @Test
    fun `deleteTreeUnder deletes a real path`() {
        val base = File(dir, "base").apply { mkdirs() }
        File(base, "bus/pci/devices/0000:00:02.0").apply { mkdirs() }
        File(base, "bus/pci/devices/0000:00:02.0/vendor").writeText("0x5143")
        link(File(base, "bus/pci/devices/0000:00:02.0/driver"), outside)
        MachineInstaller.deleteTreeUnder(base, "bus/pci/devices/0000:00:02.0")
        assertFalse(File(base, "bus/pci/devices/0000:00:02.0").exists())
        assertTrue(File(base, "bus/pci/devices").isDirectory)
        assertEquals("keep", File(outside, "keep").readText())
    }

    @Test
    fun `no code uses deleteRecursively`() {
        val banned = ".delete" + "Recursively("
        val uses = listOf(File("src/main"), File("src/test"))
            .flatMap { root -> root.walkTopDown().onEnter { !Files.isSymbolicLink(it.toPath()) }.toList() }
            .filter { it.isFile && (it.extension == "kt" || it.extension == "java") }
            .filter { file -> file.readLines().any { banned in it } }
        assertTrue("src/main or src/test must exist", File("src/main").isDirectory)
        assertEquals("use MachineInstaller.deleteTree instead", emptyList<File>(), uses)
    }
}
