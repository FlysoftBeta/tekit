package app.tekit.update

import app.tekit.protocol.UpdatePhase
import app.tekit.state.UpdateState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateRecoveryTest {
    private val startedAt = 1_000L

    @Test
    fun onlyADatedOpenInstallSchedulesADeadline() {
        val pending = UpdateState(UpdatePhase.INSTALLING, 56, "abc", startedAt)
        val deadline = startedAt + UpdateRecovery.SETTLE_GRACE_MS

        assertEquals(1L, UpdateRecovery.settleDelay(pending, deadline - 1))
        assertNull(UpdateRecovery.settleDelay(pending, deadline))
        assertNull(UpdateRecovery.settleDelay(pending.copy(startedAt = 0), startedAt))
        assertNull(UpdateRecovery.settleDelay(pending.copy(phase = UpdatePhase.INSTALLED), startedAt))
    }

    @Test
    fun theInstalledTargetCompletesAnOpenInstall() {
        val settled =
            UpdateRecovery.settle(
                current = UpdateState(UpdatePhase.INSTALLING, 56, "abc", startedAt),
                installedVersionCode = 56,
                now = startedAt + 1,
            ) { "abc" }

        assertEquals(UpdatePhase.COMPLETE, settled?.phase)
        assertNull(settled?.detail)
    }

    @Test
    fun aRestartBeforeReplacingAnEqualVersionKeepsTheUpdateOpen() {
        val pending = UpdateState(UpdatePhase.INSTALLING, 56, "new", startedAt)
        assertNull(UpdateRecovery.settle(pending, 56, startedAt + 1) { "old" })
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
        assertTrue(UpdateRecovery.SETTLE_GRACE_MS >= SelfUpdate.DEFAULT_TIMEOUT_MS)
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
            ) { "abc" }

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
