package app.virtola

import android.content.Context
import android.util.Log
import java.io.File

/**
 * Integration files Virtola places into every machine (the APK's
 * assets/guest tree, mirrored into the root filesystem). They are updated
 * on each start, so changes ship with the app without setting machines up
 * again. Files the user changed are overwritten: they belong to Virtola.
 */
object GuestFiles {
    private const val TAG = "VirtolaGuestFiles"
    private const val ROOT = "guest"

    fun install(context: Context, rootfs: File) {
        runCatching { copyTree(context, ROOT, rootfs) }
            .onFailure { Log.w(TAG, "Could not install guest files", it) }
    }

    private fun copyTree(context: Context, assetPath: String, rootfs: File) {
        val children = context.assets.list(assetPath).orEmpty()
        if (children.isEmpty()) {
            // A file: assets.list() is empty for files (and empty folders).
            val bytes = context.assets.open(assetPath).use { it.readBytes() }
            val target = File(rootfs, assetPath.removePrefix("$ROOT/"))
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
        children.forEach { copyTree(context, "$assetPath/$it", rootfs) }
    }
}
