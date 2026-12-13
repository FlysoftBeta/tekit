package app.tekit

import app.tekit.protocol.UpdatePhase
import app.tekit.state.UpdateState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateRecoveryTest {
    @Test
    fun theInstalledTargetCompletesAnOpenInstall() {
        val settled =
            UpdateRecovery.settle(
                current = UpdateState(UpdatePhase.INSTALLING, 56, "abc", 1L),
                installedVersionCode = 56,
                daemonConnected = false,
            )

        assertEquals(UpdatePhase.COMPLETE, settled?.phase)
        assertNull(settled?.detail)
    }

    @Test
    fun theOldVersionWithoutADaemonFailsWithAReason() {
        val settled =
            UpdateRecovery.settle(
                current = UpdateState(UpdatePhase.INSTALLING, 56, "abc", 1L),
                installedVersionCode = 55,
                daemonConnected = false,
            )

        assertEquals(UpdatePhase.FAILED, settled?.phase)
        val detail = requireNotNull(settled).detail
        assertTrue(detail != null && detail.contains("55"))
        assertTrue(detail != null && detail.contains("56"))
    }

    @Test
    fun aLiveDaemonKeepsAnOpenInstallOpen() {
        assertNull(
            UpdateRecovery.settle(
                current = UpdateState(UpdatePhase.INSTALLING, 56, "abc", 1L),
                installedVersionCode = 55,
                daemonConnected = true,
            ),
        )
    }

    @Test
    fun anInstalledRecordCompletes() {
        val settled =
            UpdateRecovery.settle(
                current = UpdateState(UpdatePhase.INSTALLED, 56, "abc", 1L),
                installedVersionCode = 56,
                daemonConnected = false,
            )

        assertEquals(UpdatePhase.COMPLETE, settled?.phase)
    }

    @Test
    fun settledRecordsStayAsTheyAre() {
        assertNull(UpdateRecovery.settle(UpdateState(), 55, false))
        assertNull(
            UpdateRecovery.settle(UpdateState(UpdatePhase.COMPLETE, 56, "abc", 1L), 55, false),
        )
        assertNull(
            UpdateRecovery.settle(UpdateState(UpdatePhase.FAILED, 56, "abc", 1L), 55, false),
        )
    }
}
