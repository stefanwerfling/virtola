package app.virtola

import android.content.Context
import java.io.File
import java.io.InputStream

/**
 * What a machine is set up from: a base image from linuxcontainers.org and a
 * provisioning script run in it (see MachineInstaller.provision).
 *
 * [version] is the script's version: a machine set up with another one is
 * outdated, and setting it up again runs the template's current script.
 * The built-in template (Linux Mint) comes with the app; others will be
 * downloaded from a signed catalog.
 */
data class MachineTemplate(
    val id: String,
    val version: String,
    val name: String,
    val description: String,
    /** Image on linuxcontainers.org as "<distribution>/<release>", e.g. "debian/trixie". */
    val baseImage: String,
    val builtIn: Boolean,
    private val openScript: (Context) -> InputStream,
) {
    fun script(context: Context): InputStream = openScript(context)

    fun toMap(): Map<String, Any> = mapOf(
        "id" to id, "version" to version, "name" to name, "description" to description,
        "baseImage" to baseImage, "builtIn" to builtIn,
    )
}

object Templates {
    /** The template of machines that have none recorded (set up before templates existed). */
    const val DEFAULT = "mint"

    private val ID_PATTERN = Regex("[a-z0-9][a-z0-9-]{0,31}")
    private const val TEMPLATE_FILE = "template"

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

    /** All templates that machines can be set up from now. */
    fun all(@Suppress("UNUSED_PARAMETER") context: Context): List<MachineTemplate> = builtIn

    fun find(context: Context, id: String): MachineTemplate? = all(context).firstOrNull { it.id == id }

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
}
