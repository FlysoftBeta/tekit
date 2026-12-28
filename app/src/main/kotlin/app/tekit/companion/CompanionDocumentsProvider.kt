package app.tekit.companion

import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import app.tekit.AppIdentity
import app.tekit.R
import java.io.FileNotFoundException

class CompanionDocumentsProvider : DocumentsProvider() {
    override fun onCreate(): Boolean = true

    override fun queryRoots(projection: Array<out String>?): Cursor =
        MatrixCursor(projection ?: ROOT_COLUMNS).apply {
            newRow().apply {
                add(Root.COLUMN_ROOT_ID, ROOT_ID)
                add(Root.COLUMN_DOCUMENT_ID, ROOT_ID)
                add(Root.COLUMN_TITLE, "")
                add(Root.COLUMN_ICON, R.drawable.documents_root_transparent)
                add(Root.COLUMN_FLAGS, Root.FLAG_LOCAL_ONLY)
                add(Root.COLUMN_MIME_TYPES, SHORTCUT_MIME_TYPE)
            }
        }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor =
        MatrixCursor(projection ?: DOCUMENT_COLUMNS).apply {
            when {
                documentId == ROOT_ID -> newRow().apply {
                    add(Document.COLUMN_DOCUMENT_ID, ROOT_ID)
                    add(Document.COLUMN_DISPLAY_NAME, "")
                    add(Document.COLUMN_MIME_TYPE, Document.MIME_TYPE_DIR)
                    add(Document.COLUMN_FLAGS, 0)
                }
                isCompanionShortcut(documentId) -> addShortcut()
                else -> throw FileNotFoundException(documentId)
            }
        }

    override fun queryChildDocuments(
        parentDocumentId: String,
        projection: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        if (parentDocumentId != ROOT_ID) throw FileNotFoundException(parentDocumentId)
        return MatrixCursor(projection ?: DOCUMENT_COLUMNS).apply {
            if (isCompanionShortcut(SHORTCUT_ID)) addShortcut()
        }
    }

    override fun openDocument(
        documentId: String,
        mode: String,
        signal: CancellationSignal?,
    ): ParcelFileDescriptor {
        if (mode != "r" || !isCompanionShortcut(documentId)) throw FileNotFoundException(documentId)
        signal?.throwIfCanceled()
        // The shortcut opens through ACTION_VIEW and carries no file contents.
        val (read, write) = ParcelFileDescriptor.createPipe()
        write.close()
        return read
    }

    private fun isCompanionShortcut(documentId: String): Boolean =
        documentId == SHORTCUT_ID && context?.let(AppIdentity::isCompanion) == true

    private fun MatrixCursor.addShortcut() {
        newRow().apply {
            add(Document.COLUMN_DOCUMENT_ID, SHORTCUT_ID)
            add(Document.COLUMN_DISPLAY_NAME, checkNotNull(context).getString(R.string.documents_open_companion))
            add(Document.COLUMN_MIME_TYPE, SHORTCUT_MIME_TYPE)
            add(Document.COLUMN_FLAGS, 0)
        }
    }

    private companion object {
        const val ROOT_ID = "tekit"
        const val SHORTCUT_ID = "open-companion"
        const val SHORTCUT_MIME_TYPE = "application/vnd.tekit.open-companion"

        val ROOT_COLUMNS = arrayOf(
            Root.COLUMN_ROOT_ID,
            Root.COLUMN_DOCUMENT_ID,
            Root.COLUMN_TITLE,
            Root.COLUMN_ICON,
            Root.COLUMN_FLAGS,
            Root.COLUMN_MIME_TYPES,
        )

        val DOCUMENT_COLUMNS = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_FLAGS,
            Document.COLUMN_SIZE,
        )
    }
}
