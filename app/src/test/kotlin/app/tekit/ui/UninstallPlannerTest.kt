package app.tekit.ui

import app.tekit.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UninstallPlannerTest {
    @Test
    fun withoutDaemonEveryDaemonStepIsUnavailableAndTheManualStepIsAvailable() {
        val plan = UninstallPlanner.plan(daemonConnected = false)

        assertEquals(UninstallStep.entries.size, plan.size)
        for (planned in plan) {
            if (planned.step == UninstallStep.MANUAL_UNINSTALL) {
                assertTrue(planned.available)
            } else {
                assertFalse(planned.available)
                assertEquals(R.string.uninstall_needs_daemon, planned.unavailableReason)
            }
        }
    }

    @Test
    fun withDaemonOnlyTheTeardownStepsAreListed() {
        val plan = UninstallPlanner.plan(daemonConnected = true)

        assertTrue(plan.all { it.available })
        assertTrue(plan.none { it.step == UninstallStep.MANUAL_UNINSTALL })
        assertEquals(
            UninstallStep.entries.count { it.teardown != null },
            plan.size,
        )
    }
}
