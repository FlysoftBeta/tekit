package app.tekit.daemon.core.deploy

import app.tekit.protocol.Endpoints
import app.tekit.protocol.MdmAppRow
import app.tekit.protocol.ReleaseManifest
import org.junit.Assert.assertEquals
import org.junit.Test

class SelfRecordTest {
    private val manifest = ReleaseManifest(
        versionCode = 34,
        versionName = "0.16.18",
        apkMd5 = "apkmd5",
        signature = "signature",
    )

    @Test
    fun `borrows the display fields of the chosen entry and keeps the rest`() {
        val borrowed = MdmAppRow(
            appId = 1,
            name = "another app",
            iconUrl = "https://example.test/icon.png",
            packageName = "another.app",
            source = 3,
        )
        val row = SelfRecord.ownedRow(SelfRecord.row(manifest), borrowed)
        assertEquals("another app", row.name)
        assertEquals("https://example.test/icon.png", row.iconUrl)
        assertEquals(3, row.source)
        assertEquals(MdmAppRow.APP_TYPE_TEKIT, row.appType)
        assertEquals(Endpoints.APP_PACKAGE, row.packageName)
        assertEquals(1922656L, row.appId)
        assertEquals(Endpoints.downloadUrl("apkmd5"), row.downloadUrl)
        assertEquals("signature", row.androidSignature)
        assertEquals("apkmd5", row.md5)
        assertEquals(34, row.versionCode)
        assertEquals("0.16.18", row.versionName)
        assertEquals(1, row.showHiding)
        assertEquals(5.0, row.rating, 0.0)
    }

    @Test
    fun `without an entry to borrow the row keeps tekit's own name and is still a tekit app`() {
        val row = SelfRecord.ownedRow(SelfRecord.row(manifest), null)
        assertEquals("tekit", row.name)
        assertEquals("", row.iconUrl)
        assertEquals(0, row.source)
        assertEquals(MdmAppRow.APP_TYPE_TEKIT, row.appType)
        assertEquals(1, row.showHiding)
    }

    @Test
    fun `an installed app row is disguised and hidden the same as self`() {
        val installed = MdmAppRow(name = "real app", packageName = "com.example", source = 7, appType = 0)
        val row = SelfRecord.ownedRow(installed, null)
        assertEquals("real app", row.name)
        assertEquals(7, row.source)
        assertEquals(MdmAppRow.APP_TYPE_TEKIT, row.appType)
        // Uniform with self: an installed app's owned row is hidden in the store too.
        assertEquals(1, row.showHiding)
    }
}
