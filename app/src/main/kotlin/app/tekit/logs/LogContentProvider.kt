package app.tekit.logs

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.OsConstants
import app.tekit.ui.ManagementUiAuthority
import app.tekit.RuntimeRole
import app.tekit.TekitApplication
import java.io.FileNotFoundException
import java.io.IOException

/**
 * Serves the lines of one event to the app the user opens it with, without writing a file.
 *
 * The URI names the event; the saved filter at the time of opening decides which lines it has. The
 * text is rendered from the log buffer while the other app reads. The provider is not exported, so
 * only an app that was granted the URI can open it.
 */
class LogContentProvider : ContentProvider() {
    private val handler by lazy { Handler(HandlerThread("tekit-log-content").apply { start() }.looper) }

    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String = MIME_TYPE

    override fun openFile(
        uri: Uri,
        mode: String,
    ): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("log text is read-only")
        val document = document(uri)
        val callback = object : ProxyFileDescriptorCallback() {
            override fun onGetSize(): Long = document.size

            override fun onRead(
                offset: Long,
                size: Int,
                data: ByteArray,
            ): Int =
                try {
                    document.read(offset, size, data)
                } catch (failure: IOException) {
                    throw ErrnoException("onRead", OsConstants.EIO, failure)
                }

            override fun onRelease() = Unit
        }
        val storage = requireNotNull(context).getSystemService(StorageManager::class.java)
        return try {
            storage.openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, callback, handler)
        } catch (failure: IOException) {
            throw FileNotFoundException("could not open the log text: ${failure.message}")
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val row = columns.map { column ->
            when (column) {
                OpenableColumns.DISPLAY_NAME -> uri.lastPathSegment
                OpenableColumns.SIZE -> try {
                    document(uri).size
                } catch (failure: FileNotFoundException) {
                    null
                }
                else -> null
            }
        }
        return MatrixCursor(columns, 1).apply { addRow(row) }
    }

    override fun insert(
        uri: Uri,
        values: ContentValues?,
    ): Uri? = throw UnsupportedOperationException("log text is read-only")

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = throw UnsupportedOperationException("log text is read-only")

    override fun delete(
        uri: Uri,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = throw UnsupportedOperationException("log text is read-only")

    private fun document(uri: Uri): LogDocument {
        val app = requireNotNull(context).applicationContext as TekitApplication
        if (app.role != RuntimeRole.PRIMARY || !ManagementUiAuthority(app).primaryAllowed()) {
            throw FileNotFoundException("product logs are unavailable")
        }
        val runtime = app.primaryRuntime
        val eventId = uri.pathSegments.firstOrNull()?.toLongOrNull()
            ?: throw FileNotFoundException("the URI names no event")
        return try {
            runtime.logDocument(eventId)
        } catch (failure: IOException) {
            throw FileNotFoundException("could not read the log buffer: ${failure.message}")
        } ?: throw FileNotFoundException("the event has no lines left")
    }

    companion object {
        private const val AUTHORITY = "app.tekit.logs"
        const val MIME_TYPE = "text/plain"

        fun uriOf(event: LogEvent): Uri =
            Uri.Builder().scheme("content").authority(AUTHORITY)
                .appendPath(event.id.toString())
                .appendPath("tekit-log-${event.id}.txt")
                .build()
    }
}
