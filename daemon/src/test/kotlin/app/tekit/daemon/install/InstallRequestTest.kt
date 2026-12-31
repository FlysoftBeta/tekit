package app.tekit.daemon.install

import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmInstallParams
import app.tekit.protocol.MdmRow
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class InstallRequestTest {
    @Test
    fun acceptsABaseApkAlone() {
        assertEquals(1, InstallRequest.validate(params(), 1).fileCount)
    }

    @Test
    fun acceptsTheMaximumNumberOfFiles() {
        val request = InstallRequest.validate(params(), InstallRequest.MAX_FILES)

        assertEquals(InstallRequest.MAX_FILES, request.fileCount)
    }

    @Test
    fun rejectsMoreThanTheMaximumOfFiles() {
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(fileCount = InstallRequest.MAX_FILES + 1).code)
    }

    @Test
    fun rejectsAnEmptyFileList() {
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(fileCount = 0).code)
    }

    @Test
    fun rejectsABlankPackageName() {
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(packageName = " ").code)
    }

    @Test
    fun rejectsTekitItself() {
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(packageName = "app.tekit").code)
    }

    @Test
    fun rejectsAZeroVersionCode() {
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(versionCode = 0).code)
    }

    @Test
    fun rejectsANegativeVersionCode() {
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(versionCode = -1).code)
    }

    @Test
    fun rejectsANegativeSize() {
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(size = -1L).code)
    }

    @Test
    fun rejectsANonPositiveTimeout() {
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(timeoutMs = 0).code)
    }

    @Test
    fun rejectsAMissingCatalogueRow() {
        val failure = assertThrows(RpcException::class.java) {
            InstallRow.require(null, PACKAGE, VERSION_CODE, writeMethod = Methods.MdmRowWrite.name)
        }

        assertEquals(ErrorCode.BAD_REQUEST, failure.code)
        assertEquals("the catalogue has no row for $PACKAGE; write it with mdm.rowWrite first", failure.message)
    }

    @Test
    fun rejectsACatalogueRowOfAnotherVersion() {
        val failure = assertThrows(RpcException::class.java) {
            InstallRow.require(row(versionCode = 6), PACKAGE, VERSION_CODE, writeMethod = Methods.MdmRowWrite.name)
        }

        assertEquals(ErrorCode.BAD_REQUEST, failure.code)
    }

    @Test
    fun acceptsACatalogueRowOfTheRequestedVersion() {
        val current = row()
        assertEquals(current, InstallRow.require(current, PACKAGE, VERSION_CODE))
    }

    @Test
    fun selfUpdateReportsTheVersionMismatchWithItsOwnWriteInstruction() {
        val failure = assertThrows(RpcException::class.java) {
            InstallRow.require(row(packageName = Endpoints.APP_PACKAGE, versionCode = 6), Endpoints.APP_PACKAGE, 7)
        }

        assertEquals(ErrorCode.BAD_REQUEST, failure.code)
        assertEquals(
            "the catalogue row for app.tekit has version code 6, installing 7; write the matching row first",
            failure.message,
        )
    }

    private fun failureOf(
        packageName: String = PACKAGE,
        versionCode: Int = VERSION_CODE,
        size: Long = SIZE,
        fileCount: Int = 1,
        timeoutMs: Long = TIMEOUT_MS,
    ): RpcException = assertThrows(RpcException::class.java) {
        request(packageName, versionCode, size, fileCount, timeoutMs)
    }

    private fun params(
        packageName: String = PACKAGE,
        versionCode: Int = VERSION_CODE,
        size: Long = SIZE,
        timeoutMs: Long = TIMEOUT_MS,
    ): MdmInstallParams = MdmInstallParams(packageName, versionCode, size, timeoutMs)

    private fun request(
        packageName: String = PACKAGE,
        versionCode: Int = VERSION_CODE,
        size: Long = SIZE,
        fileCount: Int = 1,
        timeoutMs: Long = TIMEOUT_MS,
    ): InstallRequest = InstallRequest.validate(
        params(packageName, versionCode, size, timeoutMs),
        fileCount,
    )

    private fun row(
        packageName: String = PACKAGE,
        versionCode: Int = VERSION_CODE,
    ): MdmRow = MdmRow(
        appId = 42L,
        name = "Example",
        packageName = packageName,
        downloadUrl = "https://example.com/app.apk",
        type = 1,
        size = SIZE,
        versionCode = versionCode,
        versionName = "7.0",
        signature = SIGNATURE,
        md5 = MD5,
        rating = 4.5f,
    )

    private companion object {
        const val PACKAGE = "com.example.app"
        const val VERSION_CODE = 7
        const val SIZE = 1_024L
        const val TIMEOUT_MS = 60_000L
        const val MD5 = "0123456789abcdef0123456789abcdef"
        const val SIGNATURE = "fedcba9876543210fedcba9876543210"
    }
}
