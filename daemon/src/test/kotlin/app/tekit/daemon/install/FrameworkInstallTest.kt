package app.tekit.daemon.install

import app.tekit.daemon.system.ExpectedFile
import app.tekit.daemon.system.InstallMetadata
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameworkInstallTest {
    @Test
    fun installsTheSelfPackageThroughTheWhitelistAndSessionWithoutARefresh() {
        val events = mutableListOf<String>()
        val primitive = FrameworkInstall(
            addToWhitelist = { packageName -> events += "whitelist:$packageName" },
        )

        val result = primitive.install(
            metadata = InstallMetadata(Endpoints.APP_PACKAGE, VERSION_CODE),
            expected = listOf(ExpectedFile(SIZE, MD5)),
            fileCount = 1,
            timeoutMs = TIMEOUT_MS,
        ) {
            events += "session"
            "installed"
        }

        assertEquals("installed", result)
        assertEquals(
            listOf("whitelist:${Endpoints.APP_PACKAGE}", "session"),
            events,
        )
    }

    @Test
    fun ensuresTheWhitelistWithoutAnInstallSession() {
        val events = mutableListOf<String>()
        val primitive = FrameworkInstall(
            addToWhitelist = { packageName -> events += "whitelist:$packageName" },
        )

        primitive.ensureWhitelist(
            metadata = InstallMetadata(Endpoints.APP_PACKAGE, VERSION_CODE),
            expected = listOf(ExpectedFile(SIZE, MD5)),
            fileCount = 1,
            timeoutMs = TIMEOUT_MS,
        )

        assertEquals(listOf("whitelist:${Endpoints.APP_PACKAGE}"), events)
    }

    @Test
    fun aMalformedRequestDoesNotWriteTheWhitelistOrStartASession() {
        val events = mutableListOf<String>()
        val primitive = FrameworkInstall(
            addToWhitelist = { packageName -> events += "whitelist:$packageName" },
        )

        val failure = assertThrows(RpcException::class.java) {
            primitive.install(
                metadata = InstallMetadata(" ", VERSION_CODE),
                expected = listOf(ExpectedFile(SIZE, MD5)),
                fileCount = 1,
                timeoutMs = TIMEOUT_MS,
            ) {
                events += "session"
            }
        }

        assertEquals(ErrorCode.BAD_REQUEST, failure.code)
        assertTrue(events.isEmpty())
    }

    @Test
    fun rejectsAnInvalidExpectedFile() {
        val failure = assertThrows(RpcException::class.java) {
            FrameworkInstall(addToWhitelist = {}).install(
                metadata = InstallMetadata(Endpoints.APP_PACKAGE, VERSION_CODE),
                expected = listOf(ExpectedFile(SIZE, MD5.uppercase())),
                fileCount = 1,
                timeoutMs = TIMEOUT_MS,
            ) {
                "session"
            }
        }

        assertEquals(ErrorCode.BAD_REQUEST, failure.code)
    }

    @Test
    fun requiresOneDescriptionPerApk() {
        val failure = assertThrows(RpcException::class.java) {
            FrameworkInstall(addToWhitelist = {}).install(
                metadata = InstallMetadata("com.example.app", VERSION_CODE),
                expected = emptyList(),
                fileCount = 1,
                timeoutMs = TIMEOUT_MS,
            ) {
                "session"
            }
        }

        assertEquals(ErrorCode.BAD_REQUEST, failure.code)
    }

    private companion object {
        const val VERSION_CODE = 7L
        const val SIZE = 1_024L
        const val TIMEOUT_MS = 60_000L
        const val MD5 = "0123456789abcdef0123456789abcdef"
    }
}
