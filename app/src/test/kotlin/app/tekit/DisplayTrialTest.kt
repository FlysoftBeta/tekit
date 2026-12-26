package app.tekit

import app.tekit.protocol.DisplayRecoveryPlan
import app.tekit.state.AppStateCodec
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
        assertNull(DisplayState(baseDensity = 420).recoveryPlan())
    }

    @Test
    fun sendsTheTrialAndBaselineFromAnExistingRecordAsAPlan() {
        val reloaded = AppStateCodec.decode(
            """{"version":4,"display":{"baseDensity":420,"trial":{"density":480,"startedAt":1000}}}""",
        ).display

        assertEquals(openTrial.trial, reloaded.trial)
        assertEquals(DisplayRecoveryPlan(trialDensity = 480, restoreDensity = 420), reloaded.recoveryPlan())
    }

    @Test
    fun aRecordWithoutABaselineLeavesTheFallbackEmpty() {
        val withoutBase = DisplayState(targetDensity = 480, trial = trial)

        assertEquals(DisplayRecoveryPlan(trialDensity = 480), withoutBase.recoveryPlan())
    }
}
