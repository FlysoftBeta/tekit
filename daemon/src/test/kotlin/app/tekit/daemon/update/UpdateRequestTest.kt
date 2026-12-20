package app.tekit.daemon.update

import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.UpdateInstallParams
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class UpdateRequestTest {
    @Test
    fun acceptsTheSelfUpdate() {
        val request = UpdateRequest.validate(params(), fileCount = 1)

        assertEquals(110, request.versionCode)
        assertEquals("tekit", request.versionName)
        assertEquals(SIGNATURE, request.signature)
        assertEquals(MD5, request.md5)
        assertEquals(12_345_678L, request.size)
        assertEquals(TIMEOUT_MS, request.timeoutMs)
    }

    @Test
    fun rejectsOtherVersionNames() {
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(params(versionName = "")).code)
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(params(versionName = "1.6.0")).code)
    }

    @Test
    fun rejectsAnotherPackage() {
        assertEquals(
            ErrorCode.BAD_REQUEST,
            failureOf(params(packageName = "app.tekit.other")).code,
        )
    }

    @Test
    fun rejectsOtherVersionCodes() {
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(params(versionCode = 0)).code)
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(params(versionCode = 109)).code)
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(params(versionCode = 111)).code)
    }

    @Test
    fun rejectsANonHexSignature() {
        assertEquals(
            ErrorCode.BAD_REQUEST,
            failureOf(params(signature = "signature")).code,
        )
    }

    @Test
    fun rejectsAnEmptySignature() {
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(params(signature = "")).code)
    }

    @Test
    fun rejectsANonHexMd5() {
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(params(md5 = "not-hex")).code)
    }

    @Test
    fun rejectsAnUppercaseOrShortMd5() {
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(params(md5 = MD5.uppercase())).code)
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(params(md5 = MD5.drop(1))).code)
    }

    @Test
    fun rejectsANonPositiveSize() {
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(params(size = -1L)).code)
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(params(size = 0L)).code)
    }

    @Test
    fun rejectsANonPositiveTimeout() {
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(params(timeoutMs = 0L)).code)
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(params(timeoutMs = -1L)).code)
    }

    @Test
    fun rejectsMissingAndExtraFileDescriptors() {
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(params(), fileCount = 0).code)
        assertEquals(ErrorCode.BAD_REQUEST, failureOf(params(), fileCount = 2).code)
    }

    @Test
    fun describesAnInvalidDigest() {
        val failure = failureOf(params(md5 = "zz"))

        assertEquals("md5 zz is not 32 lowercase hex characters", failure.message)
    }

    private fun failureOf(
        params: UpdateInstallParams = params(),
        fileCount: Int = 1,
    ): RpcException = assertThrows(RpcException::class.java) {
        UpdateRequest.validate(params, fileCount)
    }

    private fun params(
        packageName: String = Endpoints.APP_PACKAGE,
        versionCode: Int = 110,
        versionName: String = "tekit",
        signature: String = SIGNATURE,
        md5: String = MD5,
        size: Long = 12_345_678L,
        timeoutMs: Long = TIMEOUT_MS,
    ): UpdateInstallParams = UpdateInstallParams(
        packageName = packageName,
        versionCode = versionCode,
        versionName = versionName,
        signature = signature,
        md5 = md5,
        size = size,
        timeoutMs = timeoutMs,
    )

    private companion object {
        const val TIMEOUT_MS = 120_000L
        const val MD5 = "0123456789abcdef0123456789abcdef"
        const val SIGNATURE = "fedcba9876543210fedcba9876543210"
    }
}
