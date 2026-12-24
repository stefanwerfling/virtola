package app.virtola

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.FileObserver
import android.provider.OpenableColumns
import android.util.Log
import android.webkit.MimeTypeMap
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Moves files between Android and machines: files shared to Virtola land in
 * the desktop user's download folder; `virtola-send` in a machine opens
 * Android's share menu for files from Linux.
 */
object FileTransfer : MachineServiceType {
    override val id = "files"

    /** Shares what the machine puts in its outbox while it runs (see [watchOutbox]). */
    override fun open(machine: MachineServiceContext): MachineService = object : MachineService {
        private var outbox: FileObserver? = null

        override fun started() {
            outbox = watchOutbox(machine.context, machine.rootfs)
        }

        override fun close() {
            outbox?.stopWatching()
        }
    }

    private const val TAG = "VirtolaTransfer"

    /** Where `virtola-send` drops requests (one guest path per line). */
    private const val OUTBOX = "tmp/virtola-outbox"

    // --- Android -> Linux ----------------------------------------------------

    /** The desktop user's download folder in [rootfs] (XDG, else ~/Downloads). */
    fun downloadDir(rootfs: File): File {
        val home = File(rootfs, "home/${MachineInstaller.DESKTOP_USER}")
        val configured = runCatching {
            File(home, ".config/user-dirs.dirs").readLines()
                .firstOrNull { it.startsWith("XDG_DOWNLOAD_DIR=") }
                ?.substringAfter('=')?.trim()?.removeSurrounding("\"")
                ?.takeIf { it.startsWith("\$HOME/") && ".." !in it.split('/') }
                ?.removePrefix("\$HOME/")
        }.getOrNull()
        return File(home, configured ?: "Downloads")
    }

    /** Copies [uris] into [dir]; returns the names they got. */
    fun receive(context: Context, uris: List<Uri>, dir: File): List<String> {
        dir.mkdirs()
        return uris.mapNotNull { uri ->
            runCatching {
                val target = uniqueFile(dir, displayName(context, uri))
                context.contentResolver.openInputStream(uri)!!.use { input ->
                    target.outputStream().use { input.copyTo(it) }
                }
                target.name
            }.onFailure { Log.w(TAG, "Could not receive $uri", it) }.getOrNull()
        }
    }

    /** Saves shared text (no file) as a text file in [dir]. */
    fun receiveText(text: String, dir: File): String {
        dir.mkdirs()
        val stamp = SimpleDateFormat("yyyy-MM-dd HH.mm.ss", Locale.ROOT).format(Date())
        val target = uniqueFile(dir, "Shared text $stamp.txt")
        target.writeText(text)
        return target.name
    }

    private fun displayName(context: Context, uri: Uri): String {
        val name = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull() ?: uri.lastPathSegment
        // Never let a name leave the folder or hide itself.
        val safe = name.orEmpty().substringAfterLast('/').trim().trimStart('.')
        return safe.ifEmpty { "Shared file" }
    }

    /** "name.ext", or "name (2).ext" and so on if taken. */
    private fun uniqueFile(dir: File, name: String): File {
        var file = File(dir, name)
        val base = name.substringBeforeLast('.', name)
        val ext = name.substring(base.length)
        var n = 2
        while (file.exists() || java.nio.file.Files.isSymbolicLink(file.toPath())) {
            file = File(dir, "$base ($n)$ext")
            n++
        }
        return file
    }

    // --- Linux -> Android ----------------------------------------------------

    /**
     * Watches the machine's outbox while it runs and opens Android's share
     * menu for each request. Stop the returned observer when the machine stops.
     */
    fun watchOutbox(context: Context, rootfs: File): FileObserver {
        val outbox = File(rootfs, OUTBOX)
        outbox.mkdirs()
        // Requests from an earlier run are stale.
        outbox.listFiles().orEmpty().forEach { it.delete() }
        val app = context.applicationContext
        return object : FileObserver(outbox, MOVED_TO or CLOSE_WRITE) {
            override fun onEvent(event: Int, path: String?) {
                if (path == null || path.startsWith(".")) return
                val request = File(outbox, path)
                val guestPaths = runCatching { request.readLines() }.getOrDefault(emptyList())
                request.delete()
                val files = guestPaths.filter { it.isNotBlank() }
                    .mapNotNull { hostFile(rootfs, it) }
                    .filter { it.isFile && it.canRead() }
                if (files.isNotEmpty()) share(app, files)
            }
        }.also { it.startWatching() }
    }

    /** Where a guest path is on Android: the shared storage or the root filesystem. */
    private fun hostFile(rootfs: File, guestPath: String): File? {
        if (!guestPath.startsWith("/") || ".." in guestPath.split('/')) return null
        val shared = MachineRunner.SHARED_STORAGE_GUEST
        return if (guestPath.startsWith("$shared/")) {
            File(android.os.Environment.getExternalStorageDirectory(), guestPath.removePrefix("$shared/"))
        } else {
            File(rootfs, guestPath.removePrefix("/"))
        }
    }

    private fun share(context: Context, files: List<File>) {
        val uris = files.map { SharedFileProvider.uriFor(it) }
        val types = files.map { mimeType(it.name) }.distinct()
        val type = types.singleOrNull()
            ?: types.map { it.substringBefore('/') }.distinct().singleOrNull()?.let { "$it/*" }
            ?: "*/*"
        val send = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
        }.apply {
            setType(type)
            clipData = ClipData.newRawUri(files[0].name, uris[0]).apply {
                uris.drop(1).forEach { addItem(ClipData.Item(it)) }
            }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(send, "Send from Linux")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { context.startActivity(chooser) }
            .onFailure { Log.w(TAG, "Could not open the share menu", it) }
    }

    fun mimeType(name: String): String =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
            ?: "application/octet-stream"
}
