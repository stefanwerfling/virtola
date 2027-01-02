package app.virtola

import android.content.Context
import android.content.pm.ApplicationInfo
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * What a machine is set up from: a base image from linuxcontainers.org and a
 * provisioning script run in it (see MachineInstaller.provision).
 *
 * [version] is the script's version: a machine set up with another one is
 * outdated, and setting it up again runs the template's current script.
 * The built-in template (Linux Mint) comes with the app; others are
 * downloaded from the signed catalog (TemplateCatalog).
 */
data class MachineTemplate(
    val id: String,
    val version: String,
    val name: String,
    val description: String,
    /** Image on linuxcontainers.org as "<distribution>/<release>", e.g. "debian/trixie". */
    val baseImage: String,
    val builtIn: Boolean,
    /** Where a downloaded one came from: "catalog" or "file" (loaded by the user). */
    val source: String = if (builtIn) "app" else "catalog",
    private val openScript: (Context) -> InputStream,
) {
    fun script(context: Context): InputStream = openScript(context)

    fun toMap(): Map<String, Any> = mapOf(
        "id" to id, "version" to version, "name" to name, "description" to description,
        "baseImage" to baseImage, "builtIn" to builtIn, "source" to source,
    )
}

object Templates {
    /** The template of machines that have none recorded (set up before templates existed). */
    const val DEFAULT = "mint"

    private val ID_PATTERN = Regex("[a-z0-9][a-z0-9-]{0,31}")
    private const val TEMPLATE_FILE = "template"
    private const val INFO = "template.json"
    private const val SCRIPT = "provision.sh"

    val builtIn = listOf(
        MachineTemplate(
            id = DEFAULT,
            version = MachineInstaller.SETUP_VERSION,
            name = "Linux Mint",
            description = "Cinnamon with Linux Mint's tools and look (LMDE 7), on Debian 13.",
            baseImage = "debian/trixie",
            builtIn = true,
        ) { it.assets.open("provision.sh") },
    )

    fun validateId(id: String) = require(ID_PATTERN.matches(id)) { "Invalid template id" }

    /** All templates that machines can be set up from now: built in, then downloaded. */
    fun all(context: Context): List<MachineTemplate> = builtIn + downloaded(context)

    fun find(context: Context, id: String): MachineTemplate? = all(context).firstOrNull { it.id == id }

    // --- Which template a machine has --------------------------------------

    /** The template machine [dir] was (or is being) set up from. */
    fun recorded(dir: File): String =
        runCatching { File(dir, TEMPLATE_FILE).readText().trim() }
            .getOrNull()
            ?.takeIf { ID_PATTERN.matches(it) }
            ?: DEFAULT

    fun hasRecord(dir: File) = File(dir, TEMPLATE_FILE).exists()

    fun record(dir: File, id: String) {
        validateId(id)
        File(dir, TEMPLATE_FILE).writeText(id + "\n")
    }

    // --- Downloaded templates ----------------------------------------------
    // files/templates/<id>/ holds template.json (its catalog entry) and
    // provision.sh; files/templates/catalog.json(.sig) the last catalog
    // whose signature held, for when the phone is offline.

    private fun root(context: Context) = File(context.filesDir, "templates")

    private fun dirOf(context: Context, id: String): File {
        validateId(id)
        return File(root(context), id)
    }

    /** The downloaded templates, read from [root] (the app's own files). */
    fun downloaded(context: Context): List<MachineTemplate> = downloadedIn(root(context))

    internal fun downloadedIn(root: File): List<MachineTemplate> =
        root.listFiles { f -> f.isDirectory && ID_PATTERN.matches(f.name) }.orEmpty()
            .sortedBy { it.name }
            .mapNotNull { dir ->
                runCatching {
                    val info = JSONObject(File(dir, INFO).readText())
                    val script = File(dir, SCRIPT)
                    check(script.isFile)
                    MachineTemplate(
                        id = dir.name,
                        version = info.getString("version"),
                        name = info.getString("name"),
                        description = info.optString("description"),
                        baseImage = info.getString("baseImage"),
                        builtIn = false,
                        source = if (info.optString("source") == "file") "file" else "catalog",
                    ) { script.inputStream() }
                }.getOrNull()
            }

    private fun isDebuggable(context: Context) =
        (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    /**
     * Where the catalog comes from. Debug builds take another one from
     * files/templates/catalog-url, to try templates before publishing them.
     */
    private fun catalogUrl(context: Context): String {
        if (isDebuggable(context)) {
            File(root(context), "catalog-url").takeIf { it.isFile }
                ?.readText()?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        return TemplateCatalog.URL
    }

    /** The catalog's entries and whether they came from the copy kept offline. */
    data class Catalog(val entries: List<CatalogEntry>, val offline: Boolean, val error: String?)

    /**
     * The catalog, fetched now if [refresh] and the network allows, else the
     * last one that was verified. Blocks; call off the main thread.
     */
    fun catalog(context: Context, refresh: Boolean = true): Catalog {
        val dir = root(context).apply { mkdirs() }
        val cached = File(dir, "catalog.json")
        val cachedSig = File(dir, "catalog.json.sig")
        val allowHttp = isDebuggable(context)
        var error: String? = null
        if (refresh) {
            try {
                val url = catalogUrl(context)
                val data = TemplateCatalog.fetch(url, TemplateCatalog.MAX_CATALOG)
                val sig = TemplateCatalog.fetch("$url.sig", 1024)
                val entries = TemplateCatalog.verified(data, sig, allowHttp = allowHttp)
                writeAtomically(cached, data)
                writeAtomically(cachedSig, sig)
                return Catalog(entries, offline = false, error = null)
            } catch (e: Exception) {
                error = e.message ?: e.javaClass.simpleName
            }
        }
        if (cached.isFile && cachedSig.isFile) {
            runCatching {
                return Catalog(
                    TemplateCatalog.verified(cached.readBytes(), cachedSig.readBytes(), allowHttp = allowHttp),
                    offline = true, error = error,
                )
            }
        }
        return Catalog(emptyList(), offline = true, error = error ?: "The template list has not been loaded yet.")
    }

    /**
     * Downloads (or updates to) the catalog's template [id]: its script,
     * checked against the signed checksum, replaces what was there. Blocks.
     */
    fun download(context: Context, id: String, installer: MachineInstaller? = null): MachineTemplate {
        validateId(id)
        val entry = catalog(context, refresh = false).entries.firstOrNull { it.id == id }
            ?: throw IOException("The template list has no template \"$id\".")
        val script = TemplateCatalog.fetch(entry.script.url, TemplateCatalog.MAX_SCRIPT.toInt())
        check(installer?.isInstallingWith(id) != true) { "A machine is being set up from this template." }
        if (script.size.toLong() != entry.script.size || TemplateCatalog.sha256(script) != entry.script.sha256) {
            throw IOException("The template's script does not match the template list; try again later.")
        }
        install(root(context), entry, script, source = "catalog")
        return downloaded(context).first { it.id == id }
    }

    // --- Template files ------------------------------------------------------
    // A .virtola-template file is a zip of a template's folder: template.json
    // (id, version, name, description, baseImage) and provision.sh, nothing
    // else (tools/templates/make-catalog.py writes one per template). Not
    // signed: the user vouches for it by loading it.

    const val MAX_FILE = 4 shl 20
    private const val MAX_INFO = 64 shl 10

    /** The template in a .virtola-template file's [data], checked; throws if it is not one. */
    fun readFile(data: ByteArray): Pair<CatalogEntry, ByteArray> {
        require(data.size <= MAX_FILE) { "The file is too large for a template." }
        var info: ByteArray? = null
        var script: ByteArray? = null
        ZipInputStream(data.inputStream()).use { zip ->
            while (true) {
                val e = zip.nextEntry ?: break
                val limit = when (e.name) {
                    INFO -> MAX_INFO
                    SCRIPT -> TemplateCatalog.MAX_SCRIPT.toInt()
                    else -> throw IOException("Not a Virtola template: it holds \"${e.name.take(60)}\".")
                }
                val bytes = readAtMost(zip, limit) ?: throw IOException("${e.name} is too large.")
                if (e.name == INFO) {
                    if (info != null) throw IOException("template.json is in the file twice.")
                    info = bytes
                } else {
                    if (script != null) throw IOException("provision.sh is in the file twice.")
                    script = bytes
                }
            }
        }
        val json = info ?: throw IOException("Not a Virtola template: template.json is missing.")
        val sh = script ?: throw IOException("Not a Virtola template: provision.sh is missing.")
        if (sh.isEmpty()) throw IOException("provision.sh is empty.")
        val entry = TemplateCatalog.entry(
            JSONObject(String(json, Charsets.UTF_8)),
            script = RemoteFile("file:provision.sh", TemplateCatalog.sha256(sh), sh.size.toLong()),
            image = null,
        )
        return entry to sh
    }

    private fun readAtMost(input: InputStream, limit: Int): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(1 shl 14)
        while (true) {
            val n = input.read(buf)
            if (n < 0) return out.toByteArray()
            out.write(buf, 0, n)
            if (out.size() > limit) return null
        }
    }

    /** Stores the template from a file's [data] (see [readFile]), replacing one with its id. */
    fun installFile(context: Context, data: ByteArray, installer: MachineInstaller): MachineTemplate {
        val (entry, script) = readFile(data)
        check(!installer.isInstallingWith(entry.id)) { "A machine is being set up from this template." }
        install(root(context), entry, script, source = "file")
        return downloaded(context).first { it.id == entry.id }
    }

    /** Puts [entry] with its [script] into [root], replacing an older version as a whole. */
    internal fun install(root: File, entry: CatalogEntry, script: ByteArray, source: String = "catalog") {
        root.mkdirs()
        val staging = File(root, ".new-${entry.id}")
        MachineInstaller.deleteTree(staging.toPath())
        staging.mkdirs()
        File(staging, SCRIPT).writeBytes(script)
        File(staging, INFO).writeText(
            JSONObject()
                .put("id", entry.id).put("version", entry.version).put("name", entry.name)
                .put("description", entry.description).put("baseImage", entry.baseImage)
                .put("scriptSha256", entry.script.sha256)
                .put("source", source)
                .toString(2),
        )
        val target = File(root, entry.id)
        val old = File(root, ".old-${entry.id}")
        MachineInstaller.deleteTree(old.toPath())
        if (target.exists() && !target.renameTo(old)) throw IOException("Cannot replace the template")
        if (!staging.renameTo(target)) {
            old.renameTo(target)
            throw IOException("Cannot store the template")
        }
        MachineInstaller.deleteTree(old.toPath())
    }

    /**
     * Removes the downloaded template [id]. Machines set up from it keep
     * running; they cannot be set up again until it is downloaded again.
     */
    fun delete(context: Context, id: String, installer: MachineInstaller) {
        validateId(id)
        require(builtIn.none { it.id == id }) { "Built-in templates cannot be removed." }
        check(!installer.isInstallingWith(id)) { "A machine is being set up from this template." }
        MachineInstaller.deleteTree(dirOf(context, id).toPath())
    }

    private fun writeAtomically(file: File, data: ByteArray) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeBytes(data)
        if (!tmp.renameTo(file)) throw IOException("Cannot write ${file.name}")
    }
}
