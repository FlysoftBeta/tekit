package app.tekit.daemon.mdm

import app.tekit.protocol.Endpoints
import app.tekit.protocol.MdmRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
        val row = SelfRegistration.row(metadata, borrowed = null)

        assertEquals(Endpoints.SELF_APP_ID, row.appId)
        assertEquals("tekit", row.name)
        assertNull(row.iconUrl)
        assertEquals(Endpoints.APP_PACKAGE, row.packageName)
        assertEquals("https://api.changyan.com/tekit/apk/${metadata.md5}.apk", row.downloadUrl)
        assertEquals(0, row.type)
        assertEquals(12_345_678L, row.size)
        assertEquals(54, row.versionCode)
        assertEquals("1.5.0", row.versionName)
        assertEquals("aa:bb:cc", row.signature)
        assertEquals(metadata.md5, row.md5)
        assertEquals(5.0f, row.rating, 0.0f)
    }

    @Test
    fun borrowsTheNameAndTypeOfAnotherCatalogueRow() {
        val row = SelfRegistration.row(metadata, borrowed = "Some Classroom App" to 2)

        assertEquals("Some Classroom App", row.name)
        assertEquals(2, row.type)
        assertEquals(Endpoints.SELF_APP_ID, row.appId)
        assertEquals(metadata.versionCode, row.versionCode)
        assertEquals(metadata.md5, row.md5)
    }

    @Test
    fun writesTheRowFromBuildMetadataWithoutASession() {
        val written = mutableListOf<MdmRow>()

        val row = SelfRegistration.write(
            metadata = metadata,
            borrow = { null },
            upsert = { written += it },
        )

        assertEquals(listOf(row), written)
        assertEquals(Endpoints.APP_PACKAGE, row.packageName)
        assertEquals(metadata.versionCode, row.versionCode)
        assertEquals(metadata.md5, row.md5)
    }

    @Test
    fun borrowsTheDisplayIdentityOnlyFromAnotherNamedCatalogueRow() {
        val self = row(Endpoints.APP_PACKAGE, name = "tekit", type = 0)
        val unnamed = row("com.example.unnamed", name = " ", type = 3)
        val other = row("com.example.other", name = "Some Classroom App", type = 2)

        assertEquals(
            "Some Classroom App" to 2,
            SelfRegistration.borrowDisplayIdentity(listOf(self, unnamed, other)),
        )
        assertNull(SelfRegistration.borrowDisplayIdentity(listOf(self)))
    }

    @Test
    fun theSelfRowOwnsTheDisplayIdentityPolicy() {
        assertTrue(
            SelfRegistration::class.java.declaredMethods.any { it.name == "borrowDisplayIdentity" },
        )
    }

    private fun row(packageName: String, name: String, type: Int): MdmRow = MdmRow(
        appId = 1L,
        name = name,
        packageName = packageName,
        downloadUrl = "https://example.com/app.apk",
        type = type,
        size = 1_024L,
        versionCode = 7,
        versionName = "7.0",
        signature = "aa:bb:cc",
        md5 = "0123456789abcdef0123456789abcdef",
        rating = 4.5f,
    )
}
