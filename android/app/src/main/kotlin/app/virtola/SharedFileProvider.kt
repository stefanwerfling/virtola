package app.virtola

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Gives other apps read access to files sent from machines. Only files
 * explicitly handed out by [uriFor] are reachable, through a random token;
 * the token is forgotten when the app process ends.
 */
class SharedFileProvider : ContentProvider() {
    override fun onCreate() = true

    private fun fileOf(uri: Uri): File =
        uri.pathSegments.firstOrNull()?.let(files::get) ?: throw FileNotFoundException(uri.toString())

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("Read only")
        return ParcelFileDescriptor.open(fileOf(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        val file = fileOf(uri)
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val values = columns.map {
            when (it) {
                OpenableColumns.DISPLAY_NAME -> file.name
                OpenableColumns.SIZE -> file.length()
                else -> null
            }
        }
        return MatrixCursor(columns, 1).apply { addRow(values) }
    }

    override fun getType(uri: Uri) = FileTransfer.mimeType(fileOf(uri).name)

    override fun insert(uri: Uri, values: ContentValues?) = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) =
        throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) =
        throw UnsupportedOperationException()

    companion object {
        private const val AUTHORITY = "app.virtola.files"
        private val files = ConcurrentHashMap<String, File>()

        fun uriFor(file: File): Uri {
            val token = UUID.randomUUID().toString()
            files[token] = file
            return Uri.Builder().scheme("content").authority(AUTHORITY)
                .appendPath(token).appendPath(file.name).build()
        }
    }
}
