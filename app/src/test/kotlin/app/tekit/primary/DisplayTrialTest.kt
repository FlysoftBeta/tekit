package app.tekit.primary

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

