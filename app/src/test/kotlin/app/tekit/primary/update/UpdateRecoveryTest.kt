package app.tekit.primary.update

import app.tekit.protocol.UpdatePhase
import app.tekit.state.UpdateState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateRecoveryTest {
    private val startedAt = 1_000L

    @Test
    fun theInstalledTargetCompletesAnOpenInstall() {
        val settled =
            UpdateRecovery.settle(
                current = UpdateState(UpdatePhase.INSTALLING, 56, "abc", startedAt),
                installedVersionCode = 56,
                now = startedAt + 1,
            )

        assertEquals(UpdatePhase.COMPLETE, settled?.phase)
        assertNull(settled?.detail)
    }

    @Test
    fun aYoungOpenInstallStaysOpen() {
        assertNull(
            UpdateRecovery.settle(
                current = UpdateState(UpdatePhase.INSTALLING, 56, "abc", startedAt),
                installedVersionCode = 55,
                now = startedAt + 1,
            ),
        )
    }

    @Test
    fun anOpenInstallPastTheGraceDeadlineFailsWithAReason() {
        val settled =
            UpdateRecovery.settle(
                current = UpdateState(UpdatePhase.INSTALLING, 56, "abc", startedAt),
                installedVersionCode = 55,
                now = startedAt + UpdateRecovery.SETTLE_GRACE_MS,
            )

        assertEquals(UpdatePhase.FAILED, settled?.phase)
        val detail = requireNotNull(settled).detail
        assertTrue(detail != null && detail.contains("55"))
        assertTrue(detail != null && detail.contains("56"))
    }

    @Test
    fun theGraceCoversTheDaemonInstallTimeout() {
        assertTrue(UpdateRecovery.SETTLE_GRACE_MS >= SelfUpdate.TOTAL_TIMEOUT_MS)
        assertTrue(
            SelfUpdate.TOTAL_TIMEOUT_MS >=
                SelfUpdate.DEFAULT_TIMEOUT_MS * SelfUpdate.INSTALL_COUNT,
        )
    }

    @Test
    fun aMainOnlyUpdateStaysOpenUntilTheManagedAppReportsTheTarget() {
        val current = UpdateState(UpdatePhase.INSTALLING, 56, "abc", startedAt)

        assertNull(
            UpdateRecovery.settle(
                current = current,
                installedVersionCode = 55,
                now = startedAt + UpdateRecovery.SETTLE_GRACE_MS - 1,
            ),
        )
        val settled =
            UpdateRecovery.settle(
                current = current,
                installedVersionCode = 55,
                now = startedAt + UpdateRecovery.SETTLE_GRACE_MS,
            )
        assertEquals(UpdatePhase.FAILED, settled?.phase)
    }

    @Test
    fun anInstalledRecordCompletes() {
        val settled =
            UpdateRecovery.settle(
                current = UpdateState(UpdatePhase.INSTALLED, 56, "abc", startedAt),
                installedVersionCode = 56,
                now = startedAt,
            )

        assertEquals(UpdatePhase.COMPLETE, settled?.phase)
    }

    @Test
    fun aLateSuccessCorrectsAPrematureFailure() {
        val settled =
            UpdateRecovery.settle(
                current = UpdateState(UpdatePhase.FAILED, 56, "abc", startedAt, "timeout"),
                installedVersionCode = 56,
                now = startedAt + 1,
            )

        assertEquals(UpdatePhase.COMPLETE, settled?.phase)
        assertNull(settled?.detail)
    }

    @Test
    fun settledRecordsStayAsTheyAre() {
        assertNull(
            UpdateRecovery.settle(UpdateState(), installedVersionCode = 55, now = startedAt),
        )
        assertNull(
            UpdateRecovery.settle(
                UpdateState(UpdatePhase.COMPLETE, 56, "abc", startedAt),
                installedVersionCode = 55,
                now = startedAt,
            ),
        )
        assertNull(
            UpdateRecovery.settle(
                UpdateState(UpdatePhase.FAILED, 56, "abc", startedAt, "timeout"),
                installedVersionCode = 55,
                now = startedAt,
            ),
        )
    }
}
