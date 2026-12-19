package app.tekit.primary.apps

import app.tekit.protocol.MdmRow
import org.junit.Assert.assertEquals
import org.junit.Test

class SystemAppStatusTest {
    @Test
    fun aCatalogueRowWithoutAnInstalledPackageIsNotInstalled() {
        assertEquals(SystemAppStatus.NOT_INSTALLED, SystemAppStatus.classify(row(), null))
    }

    @Test
    fun theInstalledVersionSelectsTheStatus() {
        assertEquals(SystemAppStatus.UPDATE_AVAILABLE, SystemAppStatus.classify(row(versionCode = 7), 6))
        assertEquals(SystemAppStatus.INSTALLED, SystemAppStatus.classify(row(versionCode = 7), 7))
        assertEquals(SystemAppStatus.VERSION_AHEAD, SystemAppStatus.classify(row(versionCode = 7), 8))
    }

    @Test
    fun aNonPositiveVersionCodeMakesTheRowInvalid() {
        assertEquals(SystemAppStatus.INVALID, SystemAppStatus.classify(row(versionCode = 0), null))
        assertEquals(SystemAppStatus.INVALID, SystemAppStatus.classify(row(versionCode = -1), 3))
    }

    @Test
    fun aNegativeSizeMakesTheRowInvalid() {
        assertEquals(SystemAppStatus.INVALID, SystemAppStatus.classify(row(size = -1), null))
    }

    @Test
    fun aDownloadUrlThatIsNotHttpsMakesTheRowInvalid() {
        assertEquals(
            SystemAppStatus.INVALID,
            SystemAppStatus.classify(row(downloadUrl = "http://cdn.example/app.apk"), null),
        )
        assertEquals(SystemAppStatus.INVALID, SystemAppStatus.classify(row(downloadUrl = ""), null))
        assertEquals(
            SystemAppStatus.INVALID,
            SystemAppStatus.classify(row(downloadUrl = "https://"), null),
        )
    }

    @Test
    fun digestsMustBeThirtyTwoLowercaseHexCharacters() {
        assertEquals(SystemAppStatus.INVALID, SystemAppStatus.classify(row(md5 = MD5.uppercase()), null))
        assertEquals(
            SystemAppStatus.INVALID,
            SystemAppStatus.classify(row(signature = SIGNATURE.uppercase()), null),
        )
        assertEquals(SystemAppStatus.INVALID, SystemAppStatus.classify(row(md5 = "abc"), null))
        assertEquals(
            SystemAppStatus.INVALID,
            SystemAppStatus.classify(row(signature = "zz".repeat(16)), null),
        )
    }

    @Test
    fun anInvalidRowStaysInvalidWhateverIsInstalled() {
        assertEquals(SystemAppStatus.INVALID, SystemAppStatus.classify(row(versionCode = 0), 0))
        assertEquals(
            SystemAppStatus.INVALID,
            SystemAppStatus.classify(row(size = -1), 1),
        )
    }

    @Test
    fun anUppercaseHttpsSchemeIsAccepted() {
        assertEquals(
            SystemAppStatus.NOT_INSTALLED,
            SystemAppStatus.classify(row(downloadUrl = "HTTPS://cdn.example/app.apk"), null),
        )
    }

    private fun row(
        versionCode: Int = 7,
        size: Long = 1_024L,
        downloadUrl: String = "https://cdn.example/app.apk",
        md5: String = MD5,
        signature: String = SIGNATURE,
    ): MdmRow = MdmRow(
        appId = 1L,
        name = "Example",
        iconUrl = null,
        packageName = "com.example.app",
        downloadUrl = downloadUrl,
        type = 1,
        size = size,
        versionCode = versionCode,
        versionName = "1.$versionCode",
        signature = signature,
        md5 = md5,
        rating = 4.5f,
    )

    private companion object {
        const val MD5 = "0123456789abcdef0123456789abcdef"
        const val SIGNATURE = "fedcba9876543210fedcba9876543210"
    }
}
