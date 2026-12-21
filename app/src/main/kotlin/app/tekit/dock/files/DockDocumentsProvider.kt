package app.tekit.dock.files

import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.os.Binder
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.util.Log
import app.tekit.ManagementAuthority
import app.tekit.R
import app.tekit.RuntimeRole
import app.tekit.TekitApplication
import java.io.FileNotFoundException

class DockDocumentsProvider : DocumentsProvider() {
    private val appContext get() = checkNotNull(context)

    override fun onCreate(): Boolean = true

    override fun queryRoots(projection: Array<out String>?): Cursor =
        MatrixCursor(projection ?: ROOT_COLUMNS, 1).apply {
            if (primaryAllowed()) {
                newRow()
                    .add(Root.COLUMN_ROOT_ID, DockDocument.ROOT_ID)
                    .add(Root.COLUMN_DOCUMENT_ID, DockDocument.DIRECTORY_ID)
                    .add(Root.COLUMN_TITLE, appContext.getString(R.string.dock_files_root))
                    .add(Root.COLUMN_ICON, android.R.drawable.ic_menu_view)
                    .add(Root.COLUMN_FLAGS, Root.FLAG_LOCAL_ONLY)
                    .add(Root.COLUMN_MIME_TYPES, DockDocument.MIME_TYPE)
            }
        }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        requireDocument(documentId == DockDocument.DIRECTORY_ID || documentId == DockDocument.DOCUMENT_ID)
        return MatrixCursor(projection ?: DOCUMENT_COLUMNS, 1).apply {
            addDocument(documentId)
        }
    }

    override fun queryChildDocuments(
        parentDocumentId: String,
        projection: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        requireDocument(parentDocumentId == DockDocument.DIRECTORY_ID)
        return MatrixCursor(projection ?: DOCUMENT_COLUMNS, 1).apply {
            addDocument(DockDocument.DOCUMENT_ID)
        }
    }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        requireDocument(documentId == DockDocument.DOCUMENT_ID && mode == "r")
        signal?.throwIfCanceled()
        // The shortcut has an empty payload. Opening its descriptor has no UI effect.
        return openPipeHelper(
            DocumentsContract.buildDocumentUri(DockDocument.authority(appContext.packageName), documentId),
            DockDocument.MIME_TYPE,
            null,
            Unit,
        ) { _, _, _, _, _ -> }
    }

    private fun requireDocument(validId: Boolean) {
        if (!validId || !primaryAllowed()) throw FileNotFoundException("Dock document unavailable")
    }

    private fun primaryAllowed(): Boolean {
        val identity = Binder.clearCallingIdentity()
        return try {
            (appContext.applicationContext as? TekitApplication)?.role == RuntimeRole.PRIMARY &&
                ManagementAuthority(appContext).primaryAllowed()
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    private fun MatrixCursor.addDocument(id: String) {
        val directory = id == DockDocument.DIRECTORY_ID
        val name = if (directory) R.string.dock_files_root else R.string.dock_files_open
        newRow()
            .add(Document.COLUMN_DOCUMENT_ID, id)
            .add(Document.COLUMN_DISPLAY_NAME, appContext.getString(name))
            .add(Document.COLUMN_MIME_TYPE, if (directory) Document.MIME_TYPE_DIR else DockDocument.MIME_TYPE)
            .add(Document.COLUMN_FLAGS, 0)
            .add(Document.COLUMN_SIZE, if (directory) null else 0L)
    }

    internal companion object {
        fun notifyRootsChanged(context: Context) {
            try {
                val rootsUri = DocumentsContract.buildRootsUri(DockDocument.authority(context.packageName))
                context.contentResolver.notifyChange(rootsUri, null, 0)
            } catch (failure: RuntimeException) {
                Log.w("DockDocumentsProvider", "Could not notify Files of Dock root changes", failure)
            }
        }

        private val ROOT_COLUMNS = arrayOf(
            Root.COLUMN_ROOT_ID,
            Root.COLUMN_DOCUMENT_ID,
            Root.COLUMN_TITLE,
            Root.COLUMN_ICON,
            Root.COLUMN_FLAGS,
            Root.COLUMN_MIME_TYPES,
        )
        private val DOCUMENT_COLUMNS = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_FLAGS,
            Document.COLUMN_SIZE,
            Document.COLUMN_LAST_MODIFIED,
        )
    }
}
