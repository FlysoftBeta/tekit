package app.tekit.daemon.mdm

import app.tekit.protocol.Endpoints
import app.tekit.protocol.MdmDisguise
import app.tekit.protocol.MdmRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SelfRegistrationTest {
    private val metadata = SelfRegistration.SelfMetadata(
        versionCode = 54,
        versionName = "1.5.0",
        signature = "aa:bb:cc",
        md5 = "0123456789abcdef0123456789abcdef",
        size = 12_345_678L,
    )

    @Test
    fun buildsTheSelfRowFromTheAppMetadata() {
        val row = SelfRegistration.row(metadata)

        assertEquals(Endpoints.SELF_APP_ID, row.appId)
        assertEquals("tekit", row.name)
        assertNull(row.iconUrl)
        assertEquals(Endpoints.APP_PACKAGE, row.packageName)
        assertEquals("https://api.changyan.com/tekit/apk/${metadata.md5}.apk", row.downloadUrl)
        assertEquals(MdmDisguise.TYPE_TEKIT, row.type)
        assertEquals(12_345_678L, row.size)
        assertEquals(54, row.versionCode)
        assertEquals("1.5.0", row.versionName)
        assertEquals("aa:bb:cc", row.signature)
        assertEquals(metadata.md5, row.md5)
        assertEquals(5.0f, row.rating, 0.0f)
    }

    @Test
    fun appliesTheSharedDisguise() {
        val row = MdmDisguise.row(
            SelfRegistration.row(metadata),
            listOf(
                MdmRow(
                    appId = 1,
                    name = "Some Classroom App",
                    iconUrl = "https://example.test/icon.png",
                    packageName = "com.example.classroom",
                    downloadUrl = "",
                    type = 1,
                    size = 0,
                    versionCode = 1,
                    versionName = "1",
                    signature = "",
                    md5 = "",
                    rating = 0f,
                ),
            ),
            setOf(Endpoints.APP_PACKAGE),
        )

        assertEquals("Some Classroom App", row.name)
        assertEquals("https://example.test/icon.png", row.iconUrl)
        assertEquals(MdmDisguise.TYPE_TEKIT, row.type)
        assertEquals(Endpoints.SELF_APP_ID, row.appId)
        assertEquals(metadata.versionCode, row.versionCode)
        assertEquals(metadata.md5, row.md5)
    }
}
