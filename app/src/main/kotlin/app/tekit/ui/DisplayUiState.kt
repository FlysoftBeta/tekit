package app.tekit.ui

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.tekit.R
import app.tekit.primary.AppliedDisplayTrial
import app.tekit.primary.DisplayBaseline
import app.tekit.primary.DisplayTrialCleanupException
import app.tekit.primary.NEEDS_DAEMON
import app.tekit.primary.PrimaryDisplay
import app.tekit.primary.PrimarySnapshot
import app.tekit.protocol.describe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** The dialog's presentation of an open density trial. */
internal data class DensityTrial(
    val applied: AppliedDisplayTrial,
    val percent: Int,
)

/** Holds the density controls and the dialog for this Settings window's trial. */
@Stable
internal class DisplayUiState(
    private val display: PrimaryDisplay,
    private val snapshot: () -> PrimarySnapshot,
    private val context: Context,
    private val scope: CoroutineScope,
    settingsBusy: MutableState<Boolean>,
    private val showMessage: (String) -> Unit,
) {
    private var busy by settingsBusy

    var densityPercent by mutableStateOf<Int?>(null)
        private set

    private var densityBaseline: DisplayBaseline? = null
    private var densityGeneration: Long? = null
    private var densityApplyJob: Job? = null

    var densityUnavailable by mutableStateOf(false)
        private set

    var trial by mutableStateOf<DensityTrial?>(null)
        private set

    fun onDaemonSessionChanged(generation: Long?) {
        cancelPendingOrOpenTrial()
        densityGeneration = generation
        densityBaseline = null
        densityPercent = null
        densityUnavailable = false
        if (generation != null) loadDensityBaseline(generation)
    }

    fun adjustDensity(delta: Int) {
        if (busy || trial != null) return
        val current = densityPercent ?: return
        densityPercent = DensityPercent.clamp(current + delta)
    }

    fun applyDensity() {
        if (busy || trial != null) return
        val generation = densityGeneration ?: return
        busy = true
        densityApplyJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val baseline = densityBaseline ?: display.baseline(generation)
                if (!isCurrentDensitySession(generation)) return@launch
                showDensityBaseline(baseline)
                if (baseline == null) {
                    showMessage(snapshot().lastError ?: NEEDS_DAEMON)
                    return@launch
                }
                val percent = checkNotNull(densityPercent)
                val target = DensityPercent.targetDensity(baseline.density, percent)
                val applied = display.start(baseline, target)
                if (isCurrentDensitySession(generation)) {
                    trial = DensityTrial(applied, percent)
                } else {
                    display.cancelAbandonedTrial(applied)
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: DisplayTrialCleanupException) {
                val message = failure.startFailure.message ?: context.getString(R.string.msg_density_failed)
                showMessage(
                    context.getString(R.string.msg_density_clear_failed, message, failure.cleanupFailure.describe()),
                )
            } catch (failure: Exception) {
                showMessage(failure.message ?: context.getString(R.string.msg_density_failed))
            } finally {
                busy = false
            }
        }
    }

    fun confirmTrial(trial: DensityTrial) = finishTrial(trial, R.string.msg_density_confirm_failed) {
        if (display.confirm(trial.applied)) {
            showMessage(context.getString(R.string.msg_density_confirmed))
        }
    }

    fun cancelTrial(trial: DensityTrial) = finishTrial(trial, R.string.msg_density_cancel_failed) {
        if (display.cancel(trial.applied)) restoreDensity(trial.applied)
    }

    private fun finishTrial(
        trial: DensityTrial,
        @StringRes failedMessage: Int,
        command: suspend () -> Unit,
    ) {
        if (this.trial !== trial) return
        this.trial = null
        busy = true
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                command()
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                restoreDensity(trial.applied)
                showMessage(failure.message ?: context.getString(failedMessage))
            } finally {
                busy = false
            }
        }
    }

    /** Releases the pending or open trial when the session changes or Settings closes. */
    fun cancelPendingOrOpenTrial() {
        densityApplyJob?.cancel()
        densityApplyJob = null
        val current = trial ?: return
        trial = null
        display.cancelAbandonedTrial(current.applied)
    }

    private fun restoreDensity(trial: AppliedDisplayTrial) {
        if (isCurrentDensitySession(trial.baseline.generation)) {
            densityPercent = DensityPercent.percentOf(trial.baseline.density, trial.previousDensity)
        }
    }

    private fun isCurrentDensitySession(generation: Long): Boolean =
        generation == densityGeneration && generation == snapshot().daemonGeneration

    private fun loadDensityBaseline(generation: Long) {
        scope.launch {
            val baseline = try {
                display.baseline(generation)
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                null
            }
            if (isCurrentDensitySession(generation)) showDensityBaseline(baseline)
        }
    }

    private fun showDensityBaseline(baseline: DisplayBaseline?) {
        densityBaseline = baseline
        densityUnavailable = baseline == null
        if (baseline != null && densityPercent == null) {
            densityPercent = DensityPercent.percentOf(
                baseline.density,
                context.resources.displayMetrics.densityDpi,
            )
        }
    }
}
