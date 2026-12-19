package app.tekit.daemon.companion

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionUninstallConfirmationTest {
    @Test
    fun packageAbsenceCanConfirmRemovalAfterAnObserverTimeout() {
        var waits = 0
        uninstallMainCompanion(
            uninstall = { throw RpcException(ErrorCode.TIMEOUT, "observer timed out") },
            isInstalled = { waits == 0 },
            waitForRemoval = { waits++ },
        )

        assertEquals(1, waits)
    }

    @Test
    fun aSuccessfulObserverWithAnInstalledPackageDoesNotConfirmRemoval() {
        var waits = 0
        val failure = assertThrows(RpcException::class.java) {
            uninstallMainCompanion(
                uninstall = {},
                isInstalled = { true },
                waitForRemoval = { waits++ },
            )
        }

        assertEquals(ErrorCode.TIMEOUT, failure.code)
        assertTrue(failure.message.orEmpty().contains("still installed"))
        assertEquals(COMPANION_REMOVE_CONFIRM_CHECKS, waits)
    }

    @Test
    fun aSuccessfulObserverWithAnUnreadablePackageStateDoesNotConfirmRemoval() {
        val failure = assertThrows(RpcException::class.java) {
            uninstallMainCompanion(
                uninstall = {},
                isInstalled = { throw RpcException(ErrorCode.UNAVAILABLE, "package service went away") },
                waitForRemoval = {},
            )
        }

        assertEquals(ErrorCode.TIMEOUT, failure.code)
        assertTrue(failure.message.orEmpty().contains("package service went away"))
    }

    @Test
    fun aSystemRefusalIsPreservedWhenThePackageRemainsInstalled() {
        val refusal = RpcException(ErrorCode.PERMISSION_DENIED, "user confirmation required")
        val failure = assertThrows(RpcException::class.java) {
            uninstallMainCompanion(
                uninstall = { throw refusal },
                isInstalled = { true },
                waitForRemoval = {},
            )
        }

        assertSame(refusal, failure)
    }
}
