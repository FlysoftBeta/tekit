package app.tekit

import app.tekit.state.DisplayState
import app.tekit.state.DisplayTrialState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DisplayTrialTest {
    private val startedAt = 1_000L

    @Test
    fun startingATrialRecordsTheBaselineTheTargetAndTheTrial() {
        val state = DisplayState().trialStarted(baseDensity = 420, targetDensity = 480, startedAt)

        assertEquals(420, state.baseDensity)
        assertEquals(480, state.targetDensity)
        assertEquals(DisplayTrialState(density = 480, startedAt = startedAt), state.trial)
    }

    @Test
    fun confirmingKeepsTheBaseAndTheConfirmedTarget() {
        val state = DisplayState(420, 480, DisplayTrialState(480, startedAt)).trialConfirmed(480)

        assertEquals(420, state.baseDensity)
        assertEquals(480, state.targetDensity)
        assertNull(state.trial)
    }

    @Test
    fun clearingDropsTheTrialAndTheTarget() {
        val state = DisplayState(420, 480, DisplayTrialState(480, startedAt)).trialCleared()

        assertEquals(420, state.baseDensity)
        assertNull(state.targetDensity)
        assertNull(state.trial)
    }

    @Test
    fun aNewTrialReplacesTheRecordedOne() {
        val state =
            DisplayState(420, 480, DisplayTrialState(480, startedAt))
                .trialStarted(baseDensity = 400, targetDensity = 340, startedAt = startedAt + 1)

        assertEquals(400, state.baseDensity)
        assertEquals(340, state.targetDensity)
        assertEquals(DisplayTrialState(340, startedAt + 1), state.trial)
    }
}

class DisplayTrialRecoveryTest {
    private val trial = DisplayTrialState(density = 480, startedAt = 1_000L)
    private val openTrial = DisplayState(baseDensity = 420, targetDensity = 480, trial = trial)

    @Test
    fun aRecordWithoutATrialNeedsNothing() {
        assertEquals(
            DisplayTrialRecovery.Decision.None,
            DisplayTrialRecovery.decide(DisplayState(baseDensity = 420), daemonConnected = true),
        )
    }

    @Test
    fun aTrialWithoutADaemonWaitsForTheNextAttach() {
        assertEquals(
            DisplayTrialRecovery.Decision.AwaitDaemon,
            DisplayTrialRecovery.decide(openTrial, daemonConnected = false),
        )
    }

    @Test
    fun aTrialWithADaemonIsRecovered() {
        assertEquals(
            DisplayTrialRecovery.Decision.Recover,
            DisplayTrialRecovery.decide(openTrial, daemonConnected = true),
        )
    }

    @Test
    fun aKnownBaseIsRestoredWhileTheTrialDensityIsStillForced() {
        assertEquals(420, DisplayTrialRecovery.restoreDensity(openTrial, deviceDensity = 480))
    }

    @Test
    fun aKnownBaseIsNotRestoredOnceTheDeviceLeftTheTrial() {
        assertNull(DisplayTrialRecovery.restoreDensity(openTrial, deviceDensity = 420))
        assertNull(DisplayTrialRecovery.restoreDensity(openTrial, deviceDensity = 440))
    }

    @Test
    fun anUnknownBaseCannotRestore() {
        val withoutBase = DisplayState(targetDensity = 480, trial = trial)

        assertNull(DisplayTrialRecovery.restoreDensity(withoutBase, deviceDensity = 480))
    }

    @Test
    fun anUnknownDeviceDensityRestoresConservatively() {
        assertEquals(420, DisplayTrialRecovery.restoreDensity(openTrial, deviceDensity = null))
    }

    @Test
    fun aSuccessfulAttemptClearsTheTrialAndKeepsTheBase() {
        val cleared = DisplayTrialRecovery.afterAttempt(openTrial, succeeded = true)

        assertEquals(DisplayState(baseDensity = 420), cleared)
    }

    @Test
    fun aFailedAttemptKeepsTheRecord() {
        assertNull(DisplayTrialRecovery.afterAttempt(openTrial, succeeded = false))
    }

    @Test
    fun anAttemptWithoutATrialChangesNothing() {
        assertNull(DisplayTrialRecovery.afterAttempt(DisplayState(), succeeded = true))
    }
}
