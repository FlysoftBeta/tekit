package app.tekit.dock.files

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Root
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import app.tekit.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

internal fun assertDockOpensFromFiles(activity: Activity, device: UiDevice, assertDockVisible: () -> Unit): String {
    assertPrimaryDockDocuments(InstrumentationRegistry.getInstrumentation(), activity)
    val authority = DockDocument.authority(activity.packageName)
    val openRoot = Intent(Intent.ACTION_VIEW)
        .setDataAndType(DocumentsContract.buildRootUri(authority, DockDocument.ROOT_ID), Root.MIME_TYPE_ITEM)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    val packages = activity.packageManager
    val files = packages.queryIntentActivities(
        openRoot,
        PackageManager.MATCH_DEFAULT_ONLY or PackageManager.MATCH_SYSTEM_ONLY,
    )
        .map { it.activityInfo }
        .firstOrNull {
            it.packageName != "android" &&
                packages.checkPermission(Manifest.permission.MANAGE_DOCUMENTS, it.packageName) == PackageManager.PERMISSION_GRANTED
        }
    val dockLabel = By.pkg(activity.packageName).text(activity.getString(R.string.dock_console))
    val entryLabel = files?.let { By.pkg(it.packageName).text(activity.getString(R.string.dock_files_open)) }
    try {
        if (files != null && entryLabel != null) {
            activity.startActivity(openRoot.setComponent(ComponentName(files.packageName, files.name)))
            val entry = checkNotNull(device.wait(Until.findObject(entryLabel), UI_TIMEOUT_MS)) {
                "Android Files did not show the Tekit Dock document; foreground package: ${device.currentPackageName}"
            }
            assertEquals(
                "Android Files must be in front before opening the document",
                files.packageName,
                device.currentPackageName,
            )
            assertFalse("Browsing the Tekit root opened Dock", device.hasObject(dockLabel))
            entry.click()
        } else {
            val document = DocumentsContract.buildDocumentUri(authority, DockDocument.DOCUMENT_ID)
            activity.startActivity(
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(document, DockDocument.MIME_TYPE)
                    .setPackage(activity.packageName),
            )
        }
        assertDockVisible()
        assertTrue("Could not leave Dock", device.pressBack())
        assertTrue("Dock remained visible after Back", device.wait(Until.gone(dockLabel), UI_TIMEOUT_MS) == true)
        if (entryLabel != null) {
            assertTrue(
                "Back did not return to the Tekit root in Files",
                device.wait(Until.hasObject(entryLabel), UI_TIMEOUT_MS) == true,
            )
        }
        return if (files == null) "actionView" else "documentsUi"
    } finally {
        if (device.hasObject(dockLabel)) device.pressBack()
        if (files != null && device.currentPackageName == files.packageName) device.pressBack()
    }
}

private const val UI_TIMEOUT_MS = 8_000L
