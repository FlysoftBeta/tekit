package app.tekit.primary

import app.tekit.state.DisplayState
import app.tekit.state.DisplayTrialState

/*
 * The persisted transitions of one density trial.
 *
 * The trial lives in [DisplayState] so a process death between `display.try` and its confirm or
 * cancel does not lose the record of the forced density.
 */

/** Records the trial before the daemon is asked to apply it. */
internal fun DisplayState.trialStarted(
    baseDensity: Int,
    targetDensity: Int,
    startedAt: Long,
): DisplayState =
    copy(
        baseDensity = baseDensity,
        targetDensity = targetDensity,
        trial = DisplayTrialState(density = targetDensity, startedAt = startedAt),
    )

/** Keeps the trial density and its reference baseline; the daemon drops its rollback timer. */
internal fun DisplayState.trialConfirmed(targetDensity: Int): DisplayState =
    copy(targetDensity = targetDensity, trial = null)

/** Drops the trial and its target; the daemon restored the density from before the trial. */
internal fun DisplayState.trialCleared(): DisplayState =
    copy(targetDensity = null, trial = null)
