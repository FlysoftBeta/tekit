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
    fun `borrows the display fields and type of the chosen entry and keeps the rest`() {
        val borrowed = MdmAppRow(
            appId = 1,
            name = "another app",
            iconUrl = "https://example.test/icon.png",
            packageName = "another.app",
            type = 3,
        )
        val row = SelfRecord.ownedRow(SelfRecord.row(manifest), borrowed)
        assertEquals("another app", row.name)
        assertEquals("https://example.test/icon.png", row.iconUrl)
        assertEquals(3, row.type)
        assertEquals(Endpoints.APP_PACKAGE, row.packageName)
        assertEquals(1922656L, row.appId)
        assertEquals(Endpoints.downloadUrl("apkmd5"), row.downloadUrl)
        assertEquals("signature", row.androidSignature)
        assertEquals("apkmd5", row.md5)
        assertEquals(34, row.versionCode)
        assertEquals("0.16.18", row.versionName)
        assertEquals(5.0, row.rating, 0.0)
    }

    @Test
    fun `without an entry to borrow the row keeps tekit's own identity`() {
        val row = SelfRecord.ownedRow(SelfRecord.row(manifest), null)
        assertEquals("tekit", row.name)
        assertEquals("", row.iconUrl)
        assertEquals(0, row.type)
    }

    @Test
    fun `an installed app row borrows the same display fields as self`() {
        val installed = MdmAppRow(name = "real app", packageName = "com.example", type = 7)
        val borrowed = MdmAppRow(name = "borrowed", iconUrl = "icon", packageName = "other", type = 9)
        val row = SelfRecord.ownedRow(installed, borrowed)
        assertEquals("borrowed", row.name)
        assertEquals("icon", row.iconUrl)
        assertEquals(9, row.type)
    }
}
