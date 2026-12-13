package app.tekit.daemon.install

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmInstallParams
import app.tekit.protocol.MdmRow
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
    fun rejectsMoreThanEightFiles() {
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(fileCount = 9).code)
    }

    @Test
    fun rejectsAnEmptyFileList() {
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(fileCount = 0).code)
    }

    @Test
    fun rejectsABlankPackageName() {
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(row = row(packageName = " ")).code)
    }

    @Test
    fun rejectsAZeroVersionCode() {
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(row = row(versionCode = 0)).code)
    }

    @Test
    fun rejectsANegativeVersionCode() {
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(row = row(versionCode = -1)).code)
    }

    @Test
    fun rejectsANonFiniteRating() {
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(row = row(rating = Float.NaN)).code)
        assertEquals(
            ErrorCode.BAD_REQUEST,
            failureOf(row = row(rating = Float.POSITIVE_INFINITY)).code,
        )
    }

    @Test
    fun rejectsANonHexMd5() {
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(row = row(md5 = "not-hex")).code)
    }

    @Test
    fun rejectsANonHexSignature() {
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(row = row(signature = "signature")).code)
    }

    @Test
    fun rejectsANonPositiveTimeout() {
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(timeoutMs = 0).code)
    }

    private fun failureOf(
        row: MdmRow = row(),
        fileCount: Int = 1,
        timeoutMs: Long = TIMEOUT_MS,
    ): RpcException = assertThrows(RpcException::class.java) {
        InstallRequest.validate(MdmInstallParams(row, timeoutMs), fileCount)
    }

    private fun params(
        row: MdmRow = row(),
        timeoutMs: Long = TIMEOUT_MS,
    ): MdmInstallParams = MdmInstallParams(row, timeoutMs)

    private fun row(
        packageName: String = "com.example.app",
        versionCode: Int = 7,
        rating: Float = 4.5f,
        md5: String = MD5,
        signature: String = SIGNATURE,
    ): MdmRow = MdmRow(
        appId = 42L,
        name = "Example",
        packageName = packageName,
        downloadUrl = "https://example.com/app.apk",
        type = 1,
        size = 1_024L,
        versionCode = versionCode,
        versionName = "7.0",
        signature = signature,
        md5 = md5,
        rating = rating,
    )

    private companion object {
        const val TIMEOUT_MS = 60_000L
        const val MD5 = "0123456789abcdef0123456789abcdef"
        const val SIGNATURE = "fedcba9876543210fedcba9876543210"
    }
}
