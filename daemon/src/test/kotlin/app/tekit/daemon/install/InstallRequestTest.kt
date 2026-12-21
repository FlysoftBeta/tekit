package app.tekit.daemon.install

import app.tekit.daemon.system.ExpectedFile
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.InstallFile
import app.tekit.protocol.MdmInstallParams
import app.tekit.protocol.MdmRow
import app.tekit.protocol.ProfileInstallParams
import app.tekit.protocol.RpcException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class InstallRequestTest {
    @Test
    fun acceptsABaseApkAlone() {
        assertEquals(listOf(ExpectedFile(SIZE, MD5)), InstallRequest.validate(params(), 1).files)
    }

    @Test
    fun acceptsAProfileInstallVersionCodeBeyondInt() {
        val versionCode = 0x1_0000_0002L
        val request = InstallRequest.validate(
            ProfileInstallParams(PACKAGE, versionCode, listOf(InstallFile(SIZE, MD5)), TIMEOUT_MS),
            1,
        )

        assertEquals(versionCode, request.versionCode)
        assertEquals(listOf(ExpectedFile(SIZE, MD5)), request.files)
    }

    @Test
    fun acceptsTheMaximumNumberOfFiles() {
        val request = InstallRequest.validate(
            params(fileCount = InstallRequest.MAX_FILES),
            InstallRequest.MAX_FILES,
        )

        assertEquals(InstallRequest.MAX_FILES, request.files.size)
    }

    @Test
    fun rejectsDescriptionsThatDoNotMatchTheDescriptors() {
        val failure = assertThrows(RpcException::class.java) {
            InstallRequest.validate(params(fileCount = 1), 2)
        }

        assertEquals(ErrorCode.BAD_REQUEST, failure.code)
    }

    @Test
    fun rejectsAMalformedMd5() {
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(md5 = MD5.uppercase()).code)
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(md5 = "zz").code)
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
    fun acceptsAnUnknownSize() {
        assertEquals(0L, InstallRequest.validate(params(size = 0L), 1).files.single().size)
    }

    @Test
    fun rejectsANonPositiveTimeout() {
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(timeoutMs = 0).code)
    }

    @Test
    fun rejectsAMissingCatalogueRow() {
        val failure = assertThrows(RpcException::class.java) {
            InstallRow.require(null, request())
        }

        assertEquals(ErrorCode.BAD_REQUEST, failure.code)
    }

    @Test
    fun rejectsACatalogueRowOfAnotherVersion() {
        val failure = assertThrows(RpcException::class.java) {
            InstallRow.require(row(versionCode = 6), request(versionCode = 7))
        }

        assertEquals(ErrorCode.BAD_REQUEST, failure.code)
    }

    @Test
    fun acceptsACatalogueRowOfTheRequestedVersion() {
        InstallRow.require(row(versionCode = 7), request(versionCode = 7))
    }

    private fun failureOf(
        packageName: String = PACKAGE,
        versionCode: Int = VERSION_CODE,
        size: Long = SIZE,
        md5: String = MD5,
        fileCount: Int = 1,
        timeoutMs: Long = TIMEOUT_MS,
    ): RpcException = assertThrows(RpcException::class.java) {
        InstallRequest.validate(
            params(packageName, versionCode, size, md5, maxOf(fileCount, 1), timeoutMs),
            fileCount,
        )
    }

    private fun params(
        packageName: String = PACKAGE,
        versionCode: Int = VERSION_CODE,
        size: Long = SIZE,
        md5: String = MD5,
        fileCount: Int = 1,
        timeoutMs: Long = TIMEOUT_MS,
    ): MdmInstallParams =
        MdmInstallParams(packageName, versionCode, List(fileCount) { InstallFile(size, md5) }, timeoutMs)

    private fun request(versionCode: Int = VERSION_CODE): InstallRequest =
        InstallRequest.validate(params(versionCode = versionCode), 1)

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
