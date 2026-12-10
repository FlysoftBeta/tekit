package app.tekit.daemon.core.mdm

import app.tekit.protocol.Endpoints
import app.tekit.protocol.MdmAppRow
import org.junit.Assert.assertEquals
import org.junit.Test

class ServiceAppInfoStoreTest {
    private val row = MdmAppRow(
        appId = 1922656L,
        name = "tekit",
        iconUrl = "https://example.test/icon.png",
        packageName = Endpoints.APP_PACKAGE,
        downloadUrl = "https://example.test/tekit.apk",
        androidSignature = "signature",
        md5 = "apkmd5",
        size = 1234L,
        versionCode = 34,
        versionName = "0.16.18",
        rating = 5.0,
        type = 2,
    )

    @Test
    fun `writes the provider keys, null limit version and no install times`() {
        assertEquals(
            mapOf(
                Endpoints.MDM_APP_INFO_APP_ID to 1922656L,
                Endpoints.MDM_APP_INFO_NAME to "tekit",
                Endpoints.MDM_APP_INFO_ICON to "https://example.test/icon.png",
                Endpoints.MDM_APP_INFO_PACKAGE_NAME to Endpoints.APP_PACKAGE,
                Endpoints.MDM_APP_INFO_DOWNLOAD_URL to "https://example.test/tekit.apk",
                Endpoints.MDM_APP_INFO_TYPE to 2,
                Endpoints.MDM_APP_INFO_SIZE to 1234L,
                Endpoints.MDM_APP_INFO_VERSION_CODE to 34,
                Endpoints.MDM_APP_INFO_VERSION_NAME to "0.16.18",
                Endpoints.MDM_APP_INFO_IS_LIMIT_VERSION to null,
                Endpoints.MDM_APP_INFO_APP_SIGNATURE to "signature",
                Endpoints.MDM_APP_INFO_MD5 to "apkmd5",
                Endpoints.MDM_APP_INFO_RATING to 5.0f,
            ),
            row.toWriteValues(),
        )
    }

    @Test
    fun `a blank icon is written as null`() {
        assertEquals(null, row.copy(iconUrl = "").toWriteValues()[Endpoints.MDM_APP_INFO_ICON])
    }

    @Test
    fun `reads a catalogue row by column and defaults the missing ones`() {
        val read = appInfoRow(
            mapOf(
                "APP_ID" to 1922656L,
                "NAME" to "tekit",
                "PACKAGE_NAME" to Endpoints.APP_PACKAGE,
                "SIZE" to 1234L,
                "VERSION_CODE" to 34L,
                "RATING" to 5.0,
                "TYPE" to 2L,
                "ICON" to null,
            ),
        )
        assertEquals(1922656L, read.appId)
        assertEquals("tekit", read.name)
        assertEquals("", read.iconUrl)
        assertEquals(Endpoints.APP_PACKAGE, read.packageName)
        assertEquals("", read.downloadUrl)
        assertEquals(1234L, read.size)
        assertEquals(34, read.versionCode)
        assertEquals(5.0, read.rating, 0.0)
        assertEquals(2, read.type)
    }
}
