package app.tekit.daemon.system

import org.junit.Assert.assertEquals
import org.junit.Test

class UninstallResultTest {
    @Test
    fun aSucceededDeleteIsDoneWithoutCheckingThePackageAgain() {
        var checked = false

        val outcome = UninstallResult.outcome(UninstallResult.DELETE_SUCCEEDED) {
            checked = true
            true
        }

        assertEquals(UninstallOutcome.DONE, outcome)
        assertEquals(false, checked)
    }

    @Test
    fun anInternalFailureWithAnAbsentPackageIsSuccess() {
        val outcome = UninstallResult.outcome(UninstallResult.DELETE_FAILED_INTERNAL_ERROR) { false }

        assertEquals(UninstallOutcome.DONE, outcome)
    }

    @Test
    fun anInternalFailureWithThePackageStillInstalledIsAFailure() {
        val outcome = UninstallResult.outcome(UninstallResult.DELETE_FAILED_INTERNAL_ERROR) { true }

        assertEquals(UninstallOutcome.FAILED, outcome)
    }

    @Test
    fun userConfirmationIsNotAFailureOfTheDelete() {
        val outcome = UninstallResult.outcome(UninstallResult.AWAITING_USER) { true }

        assertEquals(UninstallOutcome.NEEDS_USER, outcome)
    }

    @Test
    fun anyOtherReturnCodeIsAFailure() {
        for (code in listOf(-2, -3, 0, 2)) {
            assertEquals(
                "return code $code",
                UninstallOutcome.FAILED,
                UninstallResult.outcome(code) { false },
            )
        }
    }
}
