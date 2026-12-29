package app.virtola

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec

/** What the app takes from a template catalog: only what was signed, and only what it understands. */
class TemplateCatalogTest {

    private val keys: KeyPair = KeyPairGenerator.getInstance("EC").run {
        initialize(ECGenParameterSpec("secp256r1"))
        generateKeyPair()
    }

    private fun sign(data: ByteArray, key: KeyPair = keys): ByteArray =
        Signature.getInstance("SHA256withECDSA").run {
            initSign(key.private)
            update(data)
            sign()
        }

    private fun entry(id: String = "debian-minimal", url: String = "https://example.org/debian-minimal-1.sh") =
        JSONObject()
            .put("id", id).put("version", "1").put("name", "Debian (XFCE)")
            .put("description", "Lean").put("baseImage", "debian/trixie")
            .put("script", JSONObject().put("url", url).put("sha256", "a".repeat(64)).put("size", 1234))

    private fun catalog(vararg entries: JSONObject, format: Int = 1): ByteArray =
        JSONObject().put("format", format).put("templates", JSONArray(entries.toList())).toString().toByteArray()

    private fun verify(data: ByteArray, allowHttp: Boolean = false) =
        TemplateCatalog.verified(data, sign(data), keys.public, allowHttp)

    @Test
    fun readsASignedCatalog() {
        val e = verify(catalog(entry())).single()
        assertEquals("debian-minimal", e.id)
        assertEquals("1", e.version)
        assertEquals("debian/trixie", e.baseImage)
        assertEquals(RemoteFile("https://example.org/debian-minimal-1.sh", "a".repeat(64), 1234), e.script)
        assertNull(e.image)
    }

    @Test
    fun refusesWhatWasNotSigned() {
        val data = catalog(entry())
        val changed = String(data).replace("Lean", "Evil").toByteArray()
        assertThrows(IOException::class.java) { TemplateCatalog.verified(changed, sign(data), keys.public) }
        val other = KeyPairGenerator.getInstance("EC").run {
            initialize(ECGenParameterSpec("secp256r1"))
            generateKeyPair()
        }
        assertThrows(IOException::class.java) { TemplateCatalog.verified(data, sign(data, other), keys.public) }
        assertThrows(IOException::class.java) { TemplateCatalog.verified(data, byteArrayOf(1, 2, 3), keys.public) }
        // Nor with the key built into the app.
        assertThrows(IOException::class.java) { TemplateCatalog.verified(data, sign(data)) }
    }

    @Test
    fun filesComeOverHttpsOnly() {
        assertThrows(IllegalArgumentException::class.java) {
            verify(catalog(entry(url = "http://example.org/x.sh")))
        }
        // Debug builds: plain HTTP from the phone itself (adb reverse), nowhere else.
        assertEquals(1, verify(catalog(entry(url = "http://127.0.0.1:8765/x.sh")), allowHttp = true).size)
        assertThrows(IllegalArgumentException::class.java) {
            verify(catalog(entry(url = "http://example.org/x.sh")), allowHttp = true)
        }
        assertThrows(IllegalArgumentException::class.java) {
            verify(catalog(entry(url = "http://127.0.0.1:8765/x.sh")))
        }
    }

    @Test
    fun refusesWhatItDoesNotUnderstand() {
        assertThrows(IOException::class.java) { verify(catalog(entry(), format = 2)) }
        assertThrows(IllegalArgumentException::class.java) { verify(catalog(entry(id = "mint"))) }
        assertThrows(IllegalArgumentException::class.java) { verify(catalog(entry(id = "../x"))) }
        assertThrows(IllegalArgumentException::class.java) { verify(catalog(entry(), entry())) }
        assertThrows(IllegalArgumentException::class.java) {
            verify(catalog(entry().put("baseImage", "../../etc")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            verify(catalog(entry().put("version", "1 2")))
        }
        val badSha = entry().apply { getJSONObject("script").put("sha256", "XYZ") }
        assertThrows(IllegalArgumentException::class.java) { verify(catalog(badSha)) }
        val huge = entry().apply { getJSONObject("script").put("size", TemplateCatalog.MAX_SCRIPT + 1) }
        assertThrows(IllegalArgumentException::class.java) { verify(catalog(huge)) }
    }

    @Test
    fun theBuiltInKeyIsAnEcKey() {
        assertEquals("EC", TemplateCatalog.publicKey.algorithm)
    }
}
