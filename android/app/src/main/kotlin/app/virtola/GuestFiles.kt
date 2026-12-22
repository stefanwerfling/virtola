package app.virtola

import android.content.Context
import android.util.Log
import java.io.File

/**
 * Integration files Virtola places into every machine (the APK's
 * assets/guest tree, mirrored into the root filesystem). They are updated
 * on each start, so changes ship with the app without setting machines up
 * again. Files the user changed are overwritten: they belong to Virtola.
 * Files an earlier version placed but this one no longer ships are removed.
 */
object GuestFiles {
    private const val TAG = "VirtolaGuestFiles"
    private const val ROOT = "guest"

    /** Lists the files placed by the last start, one path per line. */
    private const val MANIFEST = "usr/local/lib/virtola/guest-files"

    /**
     * Files versions without [MANIFEST] placed and later dropped, so
     * machines from then lose them too.
     */
    private val DROPPED_BEFORE_MANIFEST = listOf(
        "etc/firefox-esr/virtola.js",
        "usr/local/bin/virtola-mic-watch",
    )

    fun install(context: Context, rootfs: File) {
        runCatching {
            val shipped = ArrayList<String>()
            copyTree(context, ROOT, rootfs, shipped)
            removeDropped(rootfs, shipped.toSet())
        }.onFailure { Log.w(TAG, "Could not install guest files", it) }
    }

    private fun removeDropped(rootfs: File, shipped: Set<String>) {
        val manifest = File(rootfs, MANIFEST)
        val placed = if (manifest.isFile) manifest.readLines().filter { it.isNotBlank() }
        else DROPPED_BEFORE_MANIFEST
        // The guest can write the manifest: delete only inside the root
        // filesystem, and never through a folder that links elsewhere.
        val root = rootfs.canonicalPath + File.separator
        for (path in placed) {
            if (path in shipped) continue
            val file = File(rootfs, path)
            val folder = file.parentFile?.canonicalFile ?: continue
            if (!(folder.path + File.separator).startsWith(root)) continue
            val inside = File(folder, file.name)
            if (inside.isFile && inside.delete()) Log.i(TAG, "Removed $path, no longer shipped")
        }
        val text = shipped.sorted().joinToString("\n", postfix = "\n")
        if (manifest.isFile && manifest.readText() == text) return
        manifest.parentFile?.mkdirs()
        val tmp = File(manifest.parentFile, ".${manifest.name}.virtola-tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(manifest)) tmp.delete()
    }

    private fun copyTree(context: Context, assetPath: String, rootfs: File, shipped: MutableList<String>) {
        val children = context.assets.list(assetPath).orEmpty()
        if (children.isEmpty()) {
            // A file: assets.list() is empty for files (and empty folders).
            val bytes = context.assets.open(assetPath).use { it.readBytes() }
            val path = assetPath.removePrefix("$ROOT/")
            shipped += path
            val target = File(rootfs, path)
            if (target.isFile && target.readBytes().contentEquals(bytes)) return
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, ".${target.name}.virtola-tmp")
            tmp.writeBytes(bytes)
            if ("/bin/" in "/${target.path}") tmp.setExecutable(true, false)
            if (!tmp.renameTo(target)) {
                tmp.delete()
                error("Could not write $target")
            }
            return
        }
        children.forEach { copyTree(context, "$assetPath/$it", rootfs, shipped) }
    }
}
