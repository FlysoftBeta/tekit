package app.tekit

import app.tekit.state.DisplayState
import app.tekit.state.DisplayTrialState

/*
 * The persisted transitions of one density trial.
 *
 * The trial lives in [DisplayState] so a process death between `display.try` and its confirm or
 * cancel cannot silently leave the forced density behind: the runtime reconciles the record on
 * start and on every daemon attach.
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

/**
 * The decision the runtime makes for a trial record left by an earlier process.
 *
 * The runtime only settles the record while a daemon is attached: a trial without a daemon cannot
 * be rolled back, so it stays in `AppState.display` until the next attach. While this process owns
 * a live trial the UI is the record's owner and the runtime leaves it alone.
 */
internal object DisplayTrialRecovery {
    sealed interface Decision {
        /** No trial is recorded. */
        data object None : Decision

        /** A trial is recorded but no daemon is attached; keep it for the next attach. */
        data object AwaitDaemon : Decision

        /** A daemon is attached; cancel and settle the record. */
        data object Recover : Decision
    }

    fun decide(display: DisplayState, daemonConnected: Boolean): Decision =
        when {
            display.trial == null -> Decision.None
            !daemonConnected -> Decision.AwaitDaemon
            else -> Decision.Recover
        }

    /**
     * The density to force and confirm after `display.cancel`, or null when no restore is needed.
     *
     * `DisplayDensity.apply` clears the forced override when the requested density equals the
     * panel's initial density, so requesting [DisplayState.baseDensity] is how a killed daemon's
     * leftover override is removed. It is only requested while the device still reports the trial
     * density (or reports no density at all): another value means the trial is no longer in effect
     * or the user changed the density after the trial, and the record must not undo that.
     */
    fun restoreDensity(display: DisplayState, deviceDensity: Int?): Int? {
        val trial = display.trial ?: return null
        val base = display.baseDensity ?: return null
        return if (deviceDensity == null || deviceDensity == trial.density) base else null
    }

    /**
     * The record to persist after a recovery attempt, or null when the record must stay.
     *
     * A failed attempt keeps the trial so the next attach or start retries it; a successful
     * attempt drops the trial and its target but keeps the measured base as the reference for a
     * later trial.
     */
    fun afterAttempt(display: DisplayState, succeeded: Boolean): DisplayState? =
        when {
            !succeeded -> null
            display.trial == null -> null
            else -> display.trialCleared()
        }
}
