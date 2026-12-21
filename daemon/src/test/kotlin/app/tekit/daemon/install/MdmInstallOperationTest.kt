package app.tekit.daemon.install

import app.tekit.daemon.system.ExpectedFile
import app.tekit.daemon.system.InstallMetadata
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class MdmInstallOperationTest {
    @Test
    fun writesTheWhitelistRunsTheSessionAndRefreshesAfterwards() {
        val events = mutableListOf<String>()
        val operation = MdmInstallOperation(
            framework = FrameworkInstall(
                addToWhitelist = { packageName -> events += "whitelist:$packageName" },
            ),
            refresh = { events += "refresh" },
        )

        operation.install(
            metadata = InstallMetadata(Endpoints.APP_PACKAGE, VERSION_CODE),
            expected = listOf(ExpectedFile(SIZE, MD5)),
            fileCount = 1,
            timeoutMs = TIMEOUT_MS,
        ) {
            events += "session"
        }

        assertEquals(
            listOf("whitelist:${Endpoints.APP_PACKAGE}", "session", "refresh"),
            events,
        )
    }

    @Test
    fun aFailedSessionDoesNotRefresh() {
        val events = mutableListOf<String>()
        val operation = MdmInstallOperation(
            framework = FrameworkInstall(
                addToWhitelist = { packageName -> events += "whitelist:$packageName" },
            ),
            refresh = { events += "refresh" },
        )

        val failure = assertThrows(RpcException::class.java) {
            operation.install(
                metadata = InstallMetadata(Endpoints.APP_PACKAGE, VERSION_CODE),
                expected = listOf(ExpectedFile(SIZE, MD5)),
                fileCount = 1,
                timeoutMs = TIMEOUT_MS,
            ) {
                events += "session"
                throw RpcException(ErrorCode.INTERNAL, "session failed")
            }
        }

        assertEquals(ErrorCode.INTERNAL, failure.code)
        assertEquals(listOf("whitelist:${Endpoints.APP_PACKAGE}", "session"), events)
    }

    private companion object {
        const val VERSION_CODE = 7L
        const val SIZE = 1_024L
        const val TIMEOUT_MS = 60_000L
        const val MD5 = "0123456789abcdef0123456789abcdef"
    }
}
