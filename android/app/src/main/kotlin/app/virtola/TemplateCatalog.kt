package app.virtola

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec

/** A file of a template in the catalog, pinned by its SHA-256. */
data class RemoteFile(val url: String, val sha256: String, val size: Long)

/** A template the catalog offers. */
data class CatalogEntry(
    val id: String,
    val version: String,
    val name: String,
    val description: String,
    val baseImage: String,
    val script: RemoteFile,
    /** A machine set up from it, ready to unpack (optional; see MachineArchive). */
    val image: RemoteFile?,
) {
    fun toMap(): Map<String, Any?> = mapOf(
        "id" to id, "version" to version, "name" to name, "description" to description,
        "baseImage" to baseImage, "imageSize" to image?.size,
    )
}

/**
 * The list of templates to download: catalog.json, signed in
 * catalog.json.sig (ECDSA P-256 over SHA-256, DER) with the key below,
 * whose private half stays with whoever publishes templates
 * (tools/templates). Every file it names is pinned by its SHA-256, so
 * what is downloaded is what was signed, wherever it is served from.
 */
object TemplateCatalog {
    const val URL = "https://github.com/stefanwerfling/virtola/releases/download/templates/catalog.json"
    const val FORMAT = 1

    /** Signing key's public half (X.509 SubjectPublicKeyInfo, hex). */
    private const val PUBLIC_KEY =
        "3059301306072a8648ce3d020106082a8648ce3d03010703420004307f31ea979d365a7e77a50fc285908910e595edfaae103102594ab304513eb441b171f10cb5efb04529aed5fcf76da91f1d0702760794b850f19e52afee20f1"

    const val MAX_CATALOG = 1 shl 20
    const val MAX_SCRIPT = 1L shl 20

    private val SHA256 = Regex("[0-9a-f]{64}")
    private val VERSION = Regex("[0-9A-Za-z.+~-]{1,32}")

    val publicKey: PublicKey by lazy { decodeKey(PUBLIC_KEY) }

    fun decodeKey(hex: String): PublicKey =
        KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(unhex(hex)))

    private fun unhex(hex: String): ByteArray {
        require(hex.length % 2 == 0)
        return ByteArray(hex.length / 2) { hex.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
    }

    /**
     * The entries of a catalog whose [signature] matches [key]; throws if
     * it does not, or if the catalog is not one this app understands.
     * [allowHttp] admits plain HTTP from this phone itself (debug builds,
     * for a catalog served over adb).
     */
    fun verified(
        data: ByteArray,
        signature: ByteArray,
        key: PublicKey = publicKey,
        allowHttp: Boolean = false,
    ): List<CatalogEntry> {
        val ok = runCatching {
            Signature.getInstance("SHA256withECDSA").run {
                initVerify(key)
                update(data)
                verify(signature)
            }
        }.getOrDefault(false)
        if (!ok) throw IOException("The template list is not signed by Virtola.")
        return parse(data, allowHttp)
    }

    private fun parse(data: ByteArray, allowHttp: Boolean): List<CatalogEntry> {
        val json = JSONObject(String(data, Charsets.UTF_8))
        val format = json.optInt("format", -1)
        if (format != FORMAT) throw IOException("The template list needs a newer Virtola (format $format).")
        val list = json.getJSONArray("templates")
        val entries = (0 until list.length()).map { i ->
            val t = list.getJSONObject(i)
            entry(
                t,
                script = file(t.getJSONObject("script"), allowHttp).also {
                    require(it.size <= MAX_SCRIPT) { "Template script too large" }
                },
                image = t.optJSONObject("image")?.let { file(it, allowHttp) },
            )
        }
        require(entries.map { it.id }.toSet().size == entries.size) { "A template is listed twice" }
        return entries
    }

    /** A template's description from [t], checked: the catalog's and a template file's. */
    fun entry(t: JSONObject, script: RemoteFile, image: RemoteFile?): CatalogEntry {
        val id = t.getString("id")
        Templates.validateId(id)
        require(Templates.builtIn.none { it.id == id }) { "\"$id\" is the name of a built-in template" }
        val version = t.getString("version")
        require(VERSION.matches(version)) { "Invalid template version" }
        return CatalogEntry(
            id = id,
            version = version,
            name = t.getString("name").take(80),
            description = t.optString("description").take(500),
            baseImage = t.getString("baseImage").also { BaseImage.validateName(it) },
            script = script,
            image = image,
        )
    }

    private fun file(f: JSONObject, allowHttp: Boolean): RemoteFile {
        val url = f.getString("url")
        val parsed = URL(url)
        val local = parsed.host == "127.0.0.1" || parsed.host == "localhost"
        require(parsed.protocol == "https" || (allowHttp && local && parsed.protocol == "http")) {
            "Template files must come over HTTPS"
        }
        val sha = f.getString("sha256")
        require(SHA256.matches(sha)) { "Invalid checksum" }
        val size = f.getLong("size")
        require(size > 0) { "Invalid size" }
        return RemoteFile(url, sha, size)
    }

    /** GETs [url], at most [max] bytes. */
    fun fetch(url: String, max: Int): ByteArray {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 30_000
        }
        try {
            if (conn.responseCode != 200) throw IOException("HTTP ${conn.responseCode} for $url")
            val out = ByteArrayOutputStream()
            conn.inputStream.use { input ->
                val buf = ByteArray(1 shl 14)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > max) throw IOException("$url is larger than expected")
                }
            }
            return out.toByteArray()
        } finally {
            conn.disconnect()
        }
    }

    fun sha256(data: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
}
