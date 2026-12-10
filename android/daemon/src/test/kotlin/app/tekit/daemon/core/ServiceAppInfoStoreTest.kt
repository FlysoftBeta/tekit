package app.tekit.daemon.core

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
        showHiding = 1,
        source = 3,
        appType = MdmAppRow.APP_TYPE_TEKIT,
    )

    @Test
    fun `writes the provider keys, fixed defaults and no source or hiding`() {
        val values = row.toWriteValues(installTime = 99L)
        assertEquals(
            mapOf(
                Endpoints.MDM_APP_INFO_APP_ID to 1922656L,
                Endpoints.MDM_APP_INFO_NAME to "tekit",
                Endpoints.MDM_APP_INFO_ICON to "https://example.test/icon.png",
                Endpoints.MDM_APP_INFO_PACKAGE_NAME to Endpoints.APP_PACKAGE,
                Endpoints.MDM_APP_INFO_DOWNLOAD_URL to "https://example.test/tekit.apk",
                Endpoints.MDM_APP_INFO_TYPE to MdmAppRow.APP_TYPE_TEKIT,
                Endpoints.MDM_APP_INFO_SIZE to 1234L,
                Endpoints.MDM_APP_INFO_VERSION_CODE to 34,
                Endpoints.MDM_APP_INFO_VERSION_NAME to "0.16.18",
                Endpoints.MDM_APP_INFO_IS_LIMIT_VERSION to 0,
                Endpoints.MDM_APP_INFO_APP_SIGNATURE to "signature",
                Endpoints.MDM_APP_INFO_MD5 to "apkmd5",
                Endpoints.MDM_APP_INFO_INSTALL_TIME to 99L,
                Endpoints.MDM_APP_INFO_UNINSTALL_TIME to 0L,
                Endpoints.MDM_APP_INFO_RATING to 5.0,
            ),
            values,
        )
    }

    @Test
    fun `reads a catalogue row back by column and defaults the missing ones`() {
        val read = appInfoRow(
            mapOf(
                "APP_ID" to 1922656L,
                "NAME" to "tekit",
                "PACKAGE_NAME" to Endpoints.APP_PACKAGE,
                "SIZE" to 1234L,
                "VERSION_CODE" to 34L,
                "RATING" to 5.0,
                "APP_TYPE" to 2L,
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
        assertEquals(2, read.appType)
        assertEquals(0, read.source)
        assertEquals(0, read.showHiding)
    }
}
