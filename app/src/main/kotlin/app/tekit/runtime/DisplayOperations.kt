package app.tekit.runtime

import android.os.SystemClock
import app.tekit.DensityPercent
import app.tekit.ProductRuntime
import app.tekit.R
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class DensityTrial(
    val targetDensity: Int,
    val percent: Int,
    val previousDensity: Int,
    val expiresAt: Long,
) {
    companion object {
        const val TIMEOUT_MS = 10_000L
    }
}

internal data class DisplayOperationState(
    val baseline: Int? = null,
    val percent: Int? = null,
    val unavailable: Boolean = false,
    val busy: Boolean = false,
    val trial: DensityTrial? = null,
)

/** Drives the daemon's density trial and the App recovery record across console lifetimes. */
internal class DisplayOperations(
    private val runtime: ProductRuntime,
    private val scope: CoroutineScope,
) {
    private val context get() = runtime.appContext
    private val mutableState = MutableStateFlow(DisplayOperationState())
    val state = mutableState.asStateFlow()
    private var timeout: Job? = null
    private var baselineLoad: Job? = null

    init {
        scope.launch {
            var connected = false
            var recovery: ProductRuntime.DisplayRecovery? = null
            runtime.snapshotFlow.collect { snapshot ->
                if (connected != snapshot.daemonConnected) {
                    connected = snapshot.daemonConnected
                    if (connected) {
                        loadBaseline()
                    } else {
                        timeout?.cancel()
                        baselineLoad?.cancel()
                        mutableState.update { DisplayOperationState(busy = it.busy) }
                    }
                }
                if (recovery != snapshot.displayRecovery) {
                    recovery = snapshot.displayRecovery
                    val density = recovery?.density
                    val baseline = state.value.baseline ?: snapshot.state.display.baseDensity
                    if (density != null && baseline != null && state.value.trial == null) {
                        mutableState.update { it.copy(percent = DensityPercent.percentOf(baseline, density)) }
                    }
                }
            }
        }
    }

    fun adjust(delta: Int) {
        if (runtime.consoleOperationBusy || state.value.trial != null) return
        val percent = state.value.percent ?: return
        mutableState.update { it.copy(percent = DensityPercent.clamp(percent + delta)) }
    }

    fun startTrial() {
        if (runtime.consoleOperationBusy || state.value.trial != null || !runtime.daemonConnected) return
        mutableState.update { it.copy(busy = true) }
        scope.launch {
            var recorded = false
            try {
                val baseline = readBaseline()
                mutableState.update { it.copy(baseline = baseline, unavailable = baseline == null) }
                if (baseline == null) {
                    runtime.showOperationMessage(runtime.lastError ?: ProductRuntime.NEEDS_DAEMON)
                    return@launch
                }
                val percent = state.value.percent ?: currentPercent(baseline)
                val target = DensityPercent.targetDensity(baseline, percent)
                val trial = withContext(Dispatchers.IO) {
                    runtime.beginDisplayTrial(baseline, target, System.currentTimeMillis())
                    recorded = true
                    val expiresAt = SystemClock.elapsedRealtime() + DensityTrial.TIMEOUT_MS
                    val previous = runtime.displayTry(target)
                    DensityTrial(target, percent, previous, expiresAt)
                }
                if (!runtime.daemonConnected) {
                    runtime.releaseDisplayTrial()
                    return@launch
                }
                mutableState.update { it.copy(percent = percent, trial = trial) }
                timeout = scope.launch {
                    delay((trial.expiresAt - SystemClock.elapsedRealtime()).coerceAtLeast(1L))
                    finish(trial, confirm = false)
                }
            } catch (failure: CancellationException) {
                if (recorded) runtime.releaseDisplayTrial()
                throw failure
            } catch (failure: Exception) {
                var message = failure.message ?: context.getString(R.string.msg_density_failed)
                if (recorded && failure is RpcException && failure.code in previewRefused) {
                    try {
                        withContext(Dispatchers.IO) { runtime.clearDisplayTrial() }
                    } catch (clearFailure: CancellationException) {
                        throw clearFailure
                    } catch (clearFailure: Exception) {
                        message = context.getString(R.string.msg_density_clear_failed, message, clearFailure.describe())
                    }
                } else if (recorded) {
                    runtime.releaseDisplayTrial()
                }
                runtime.showOperationMessage(message)
            } finally {
                mutableState.update { it.copy(busy = false) }
            }
        }
    }

    fun finish(trial: DensityTrial, confirm: Boolean) {
        if (state.value.trial !== trial) return
        val keep = confirm && SystemClock.elapsedRealtime() < trial.expiresAt
        timeout?.cancel()
        timeout = null
        mutableState.update { it.copy(trial = null, busy = true) }
        scope.launch {
            var kept = false
            try {
                withContext(Dispatchers.IO) {
                    if (keep) {
                        runtime.displayConfirm()
                        runtime.confirmDisplayTrial(trial.targetDensity)
                    } else {
                        runtime.displayCancel()
                        runtime.clearDisplayTrial()
                    }
                }
                kept = keep
                if (kept) runtime.showOperationMessage(context.getString(R.string.msg_density_confirmed))
            } catch (failure: CancellationException) {
                runtime.releaseDisplayTrial()
                throw failure
            } catch (failure: Exception) {
                runtime.releaseDisplayTrial()
                val message = if (keep) R.string.msg_density_confirm_failed else R.string.msg_density_cancel_failed
                runtime.showOperationMessage(failure.message ?: context.getString(message))
            } finally {
                mutableState.update {
                    val percent = if (kept) trial.percent else it.baseline?.let { baseline ->
                        DensityPercent.percentOf(baseline, trial.previousDensity)
                    }
                    it.copy(busy = false, percent = percent)
                }
            }
        }
    }

    private fun loadBaseline() {
        baselineLoad?.cancel()
        baselineLoad = scope.launch {
            val baseline = readBaseline()
            mutableState.update {
                it.copy(
                    baseline = baseline,
                    unavailable = baseline == null,
                    percent = it.percent ?: baseline?.let(::currentPercent),
                )
            }
        }
    }

    private fun currentPercent(baseline: Int) = DensityPercent.percentOf(
        baseline, context.resources.displayMetrics.densityDpi,
    )

    private suspend fun readBaseline(): Int? = runtime.state.display.baseDensity ?: try {
        withContext(Dispatchers.IO) { runtime.displayBaseline() }
    } catch (failure: CancellationException) {
        throw failure
    } catch (_: Exception) {
        null
    }

    private companion object {
        val previewRefused = setOf(
            ErrorCode.BAD_REQUEST,
            ErrorCode.PERMISSION_DENIED,
            ErrorCode.UNAVAILABLE,
            ErrorCode.UNKNOWN_METHOD,
        )
    }
}
