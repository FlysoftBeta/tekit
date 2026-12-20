package app.tekit.dock.files

import android.content.Intent
import android.provider.DocumentsContract

internal object DockDocument {
    const val ROOT_ID = "dock"
    const val DIRECTORY_ID = "dock-root"
    const val DOCUMENT_ID = "open-dock"
    const val MIME_TYPE = "application/vnd.app.tekit.dock"

    fun authority(packageName: String): String = "$packageName.dock-documents"

    fun isView(intent: Intent, packageName: String, userId: Int): Boolean {
        if (intent.action != Intent.ACTION_VIEW) return false
        val uri = intent.data ?: return false
        val authority = authority(packageName)
        val document = DocumentsContract.buildDocumentUri(authority, DOCUMENT_ID)
        return uri == document || uri == document.buildUpon().encodedAuthority("$userId@$authority").build()
    }
}
