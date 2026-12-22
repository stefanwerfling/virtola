package app.virtola

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files

/** Where unsealing may write (HomeVault.realFolder). */
class HomeVaultTest {

    private fun dirs(): Pair<File, File> {
        val base = Files.createTempDirectory("vault").toFile().apply { deleteOnExit() }
        val rootfs = File(base, "rootfs").apply { mkdirs() }
        val outside = File(base, "outside").apply { mkdirs() }
        return rootfs to outside
    }

    @Test
    fun makesMissingFolders() {
        val (rootfs, _) = dirs()
        val p = HomeVault.realFolder(rootfs, "home/user/.config")
        assertEquals(File(rootfs, "home/user/.config").toPath(), p)
        assertTrue(Files.isDirectory(p))
    }

    @Test
    fun refusesLinkOnTheWay() {
        // A crafted index: home/escape -> outside, then a file in home/escape/.
        val (rootfs, outside) = dirs()
        File(rootfs, "home").mkdirs()
        Files.createSymbolicLink(File(rootfs, "home/escape").toPath(), outside.toPath())
        assertThrows(IOException::class.java) { HomeVault.realFolder(rootfs, "home/escape") }
        assertThrows(IOException::class.java) { HomeVault.realFolder(rootfs, "home/escape/deeper") }
        assertEquals(0, outside.list()!!.size)
    }

    @Test
    fun replacesLinkedTopFolderWithoutFollowing() {
        // The guest made /home a link to the app's files: only the link goes.
        val (rootfs, outside) = dirs()
        File(outside, "keep").writeText("app data")
        Files.createSymbolicLink(File(rootfs, "home").toPath(), outside.toPath())
        val p = HomeVault.realFolder(rootfs, "home")
        assertFalse(Files.isSymbolicLink(p))
        assertTrue(Files.isDirectory(p))
        assertEquals("app data", File(outside, "keep").readText())
    }

    @Test
    fun refusesDotNames() {
        val (rootfs, _) = dirs()
        for (bad in listOf("home/../x", "home/./x", "home//x")) {
            assertThrows(IllegalArgumentException::class.java) { HomeVault.realFolder(rootfs, bad) }
        }
    }
}
