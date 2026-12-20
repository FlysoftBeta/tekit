package app.tekit.dock.files

import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import androidx.test.platform.app.InstrumentationRegistry
import app.tekit.DockActivity
import app.tekit.RuntimeRole
import app.tekit.TekitApplication
import app.tekit.currentUserId
import app.tekit.protocol.Endpoints
import java.io.FileNotFoundException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

class DockDocumentsInstrumentedTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(30)

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext.applicationContext as TekitApplication
    private val resolver get() = app.contentResolver
    private val authority get() = DockDocument.authority(app.packageName)
    private val rootUri get() = DocumentsContract.buildRootsUri(authority)
    private val documentUri get() = DocumentsContract.buildDocumentUri(authority, DockDocument.DOCUMENT_ID)

    @Test
    fun mainUserCannotBrowseDockRoot() {
        assumeTrue(currentUserId() == Endpoints.USER_ID)
        checkNotNull(resolver.query(rootUri, null, null, null, null)).use { roots ->
            assertEquals(0, roots.count)
        }
        assertThrows(FileNotFoundException::class.java) { resolver.openInputStream(documentUri)?.close() }
    }

    @Test
    fun primaryRootListsOneReadOnlyDocumentAndReadsWithoutOpeningDock() {
        assumeTrue(app.role == RuntimeRole.PRIMARY)
        assertPrimaryDockDocuments(instrumentation, app)
    }

    @Test
    fun viewIntentMustTargetExactLocalDocument() {
        val userId = currentUserId()
        val localQualifiedUri = documentUri.buildUpon().encodedAuthority("$userId@$authority").build()
        val wrongUser = documentUri.buildUpon().encodedAuthority("${userId + 1}@$authority").build()
        val directory = DocumentsContract.buildDocumentUri(authority, DockDocument.DIRECTORY_ID)
        val tree = DocumentsContract.buildTreeDocumentUri(authority, DockDocument.DOCUMENT_ID)
        val foreign = DocumentsContract.buildDocumentUri("other.dock-documents", DockDocument.DOCUMENT_ID)
        val withQuery = documentUri.buildUpon().appendQueryParameter("extra", "value").build()
        val withFragment = documentUri.buildUpon().fragment("extra").build()
        val alias = Uri.parse("content://$authority/document/%6Fpen-dock")

        assertTrue(DockDocument.isView(Intent(Intent.ACTION_VIEW, documentUri), app.packageName, userId))
        assertTrue(DockDocument.isView(Intent(Intent.ACTION_VIEW, localQualifiedUri), app.packageName, userId))
        assertFalse(DockDocument.isView(Intent(Intent.ACTION_EDIT, documentUri), app.packageName, userId))
        assertFalse(DockDocument.isView(Intent(Intent.ACTION_VIEW), app.packageName, userId))
        listOf(wrongUser, directory, tree, foreign, withQuery, withFragment, alias).forEach { uri ->
            assertFalse(
                "Unexpected Dock entry for $uri",
                DockDocument.isView(Intent(Intent.ACTION_VIEW, uri), app.packageName, userId),
            )
        }
    }
}

internal fun assertPrimaryDockDocuments(instrumentation: Instrumentation, context: Context) {
    val resolver = context.contentResolver
    val authority = DockDocument.authority(context.packageName)
    val rootUri = DocumentsContract.buildRootsUri(authority)
    val documentUri = DocumentsContract.buildDocumentUri(authority, DockDocument.DOCUMENT_ID)
    val dockLaunch = instrumentation.addMonitor(DockActivity::class.java.name, null, true)
    try {
        val directoryId = checkNotNull(resolver.query(rootUri, null, null, null, null)).use { roots ->
            assertEquals(1, roots.count)
            assertTrue(roots.moveToFirst())
            assertEquals(DockDocument.ROOT_ID, roots.getString(roots.getColumnIndexOrThrow(Root.COLUMN_ROOT_ID)))
            assertEquals("Tekit", roots.getString(roots.getColumnIndexOrThrow(Root.COLUMN_TITLE)))
            roots.getString(roots.getColumnIndexOrThrow(Root.COLUMN_DOCUMENT_ID))
        }
        val childrenUri = DocumentsContract.buildChildDocumentsUri(authority, directoryId)
        checkNotNull(resolver.query(childrenUri, null, null, null, null)).use { documents ->
            assertEquals(1, documents.count)
            assertTrue(documents.moveToFirst())
            assertEquals("打开 Dock", documents.getString(documents.getColumnIndexOrThrow(Document.COLUMN_DISPLAY_NAME)))
            assertEquals(0, documents.getInt(documents.getColumnIndexOrThrow(Document.COLUMN_FLAGS)))
        }
        assertEquals(DockDocument.MIME_TYPE, resolver.getType(documentUri))
        checkNotNull(resolver.openInputStream(documentUri)).use { assertEquals(-1, it.read()) }
        assertThrows(FileNotFoundException::class.java) { resolver.openOutputStream(documentUri)?.close() }
        assertEquals(0, dockLaunch.hits)
    } finally {
        instrumentation.removeMonitor(dockLaunch)
    }
}
