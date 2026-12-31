package app.tekit.runtime

import android.os.SystemClock
import android.util.Log
import app.tekit.DaemonRegistry
import app.tekit.DensityPercent
import app.tekit.ProductRuntime
import app.tekit.R
import app.tekit.bridge.IDaemonService
import app.tekit.protocol.DisplayBaselineParams
import app.tekit.protocol.DisplayDensityParams
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Method
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import app.tekit.recoveryPlan
import app.tekit.trialCleared
import app.tekit.trialConfirmed
import app.tekit.trialStarted
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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

/** Owns Main's density trial, daemon calls and recovery record across console lifetimes. */
internal class DisplayOperations(
    private val runtime: ProductRuntime,
    private val scope: CoroutineScope,
) {
    private class LiveTrial(val daemon: IDaemonService, val preview: DensityTrial)

    private val context get() = runtime.appContext
    private val mutableState = MutableStateFlow(DisplayOperationState())
    val state = mutableState.asStateFlow()
    private var timeout: Job? = null
    private var baselineLoad: Job? = null
    private val trialLock = Mutex()
    private var liveTrial: LiveTrial? = null

    init {
        scope.launch {
            var connected = false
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
            }
        }
    }

    /** Starts a recovery pass for a daemon that was attached when Main resumed. */
    fun recoverAttached() {
        scope.launch(Dispatchers.IO) {
            val daemon = DaemonRegistry.daemon() ?: return@launch
            val failure = recover(daemon)
            if (failure != null && runtime.isCurrentAndNormal(daemon)) runtime.reportError(failure)
        }
    }

    /** Releases a preview when its daemon goes away, leaving its durable record for recovery. */
    fun onDaemonChanged() {
        scope.launch { trialLock.withLock { dropOrphanedPreview() } }
    }

    fun adjust(delta: Int) {
        if (runtime.consoleOperationBusy || state.value.trial != null) return
        val percent = state.value.percent ?: return
        mutableState.update { it.copy(percent = DensityPercent.clamp(percent + delta)) }
    }

    fun startTrial() {
        if (runtime.consoleOperationBusy || state.value.trial != null || !runtime.daemonConnected) return
        val daemon = DaemonRegistry.daemon() ?: return
        mutableState.update { it.copy(busy = true) }
        scope.launch {
            try {
                val baseline = readBaseline(daemon)
                mutableState.update { it.copy(baseline = baseline, unavailable = baseline == null) }
                if (baseline == null) {
                    runtime.showOperationMessage(runtime.lastError ?: ProductRuntime.NEEDS_DAEMON)
                    return@launch
                }
                val percent = state.value.percent ?: currentPercent(baseline)
                val trial = withContext(Dispatchers.IO) { begin(daemon, baseline, percent) }
                if (state.value.trial !== trial) return@launch
                timeout?.cancel()
                timeout = scope.launch {
                    delay((trial.expiresAt - SystemClock.elapsedRealtime()).coerceAtLeast(1L))
                    finish(trial, confirm = false)
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                runtime.showOperationMessage(failure.message ?: context.getString(R.string.msg_density_failed))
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
            try {
                val kept = withContext(Dispatchers.IO) { complete(trial, keep) }
                if (kept) runtime.showOperationMessage(context.getString(R.string.msg_density_confirmed))
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                val message = if (keep) R.string.msg_density_confirm_failed else R.string.msg_density_cancel_failed
                runtime.showOperationMessage(failure.message ?: context.getString(message))
            } finally {
                mutableState.update { it.copy(busy = false) }
            }
        }
    }

    private suspend fun begin(daemon: IDaemonService, baseline: Int, percent: Int): DensityTrial =
        trialLock.withLock {
            requireCurrent(daemon)
            val recoveryError = recoverLocked(daemon)
            if (recoveryError != null) throw RpcException(ErrorCode.UNAVAILABLE, recoveryError)
            if (liveTrial != null) {
                throw RpcException(ErrorCode.UNAVAILABLE, "显示密度调整正在进行")
            }
            requireCurrent(daemon)
            val target = DensityPercent.targetDensity(baseline, percent)
            val startedAt = System.currentTimeMillis()
            runtime.persistState { it.copy(display = it.display.trialStarted(baseline, target, startedAt)) }
            val expiresAt = SystemClock.elapsedRealtime() + DensityTrial.TIMEOUT_MS
            val previous = try {
                call(daemon, Methods.DisplayTry, DisplayDensityParams(target), "调整显示密度失败").previousDensity
            } catch (failure: RpcException) {
                if (failure.code in previewRefused) {
                    try {
                        runtime.persistState { it.copy(display = it.display.trialCleared()) }
                    } catch (clearFailure: RuntimeException) {
                        val message = context.getString(
                            R.string.msg_density_clear_failed,
                            failure.describe(),
                            clearFailure.describe(),
                        )
                        throw IllegalStateException(message, clearFailure)
                    }
                }
                throw failure
            }
            requireCurrent(daemon)
            val trial = DensityTrial(target, percent, previous, expiresAt)
            liveTrial = LiveTrial(daemon, trial)
            mutableState.update { it.copy(percent = percent, trial = trial) }
            trial
        }

    private suspend fun complete(trial: DensityTrial, confirm: Boolean): Boolean =
        trialLock.withLock {
            val opened = liveTrial?.takeIf { it.preview === trial }
                ?: throw RpcException(ErrorCode.DISCONNECTED, ProductRuntime.NEEDS_DAEMON)
            try {
                requireCurrent(opened.daemon)
                val keep = confirm && SystemClock.elapsedRealtime() < trial.expiresAt
                if (keep) {
                    call(opened.daemon, Methods.DisplayConfirm, Unit, "确认显示密度失败")
                    runtime.persistState { it.copy(display = it.display.trialConfirmed(trial.targetDensity)) }
                } else {
                    call(opened.daemon, Methods.DisplayCancel, Unit, "取消显示密度调整失败")
                    runtime.persistState { it.copy(display = it.display.trialCleared()) }
                }
                mutableState.update {
                    val percent = if (keep) {
                        trial.percent
                    } else {
                        it.baseline?.let { baseline -> DensityPercent.percentOf(baseline, trial.previousDensity) }
                    }
                    it.copy(percent = percent)
                }
                keep
            } finally {
                liveTrial = null
            }
        }

    /** Settles a persisted trial during startup or the handshake of the current daemon. */
    suspend fun recover(daemon: IDaemonService): String? = trialLock.withLock { recoverLocked(daemon) }

    private suspend fun recoverLocked(daemon: IDaemonService): String? {
        if (!runtime.isCurrentAndNormal(daemon)) return null
        dropOrphanedPreview()
        if (liveTrial != null) return null
        val display = runtime.state.display
        val plan = display.recoveryPlan() ?: return null
        val result = try {
            runtime.daemonClient.call(Methods.DisplayRecover, plan, expectedDaemon = daemon)
        } catch (failure: RpcException) {
            Log.w(TAG, "display.recover failed: ${failure.describe()}", failure)
            return "恢复显示密度失败：${failure.describe()}"
        }
        if (!runtime.isCurrentAndNormal(daemon)) return null
        try {
            runtime.persistState { it.copy(display = it.display.trialCleared()) }
        } catch (failure: RuntimeException) {
            Log.w(TAG, "could not persist the recovered display density: ${failure.describe()}", failure)
            return "保存显示密度状态失败：${failure.describe()}"
        }
        mutableState.update {
            val baseline = it.baseline ?: display.baseDensity
            if (baseline == null) it else it.copy(percent = DensityPercent.percentOf(baseline, result.density))
        }
        Log.i(TAG, "settled display recovery at ${result.density} dpi, restored=${result.restored}")
        return null
    }

    private fun dropOrphanedPreview() {
        val opened = liveTrial ?: return
        if (DaemonRegistry.daemon()?.asBinder() === opened.daemon.asBinder()) return
        liveTrial = null
        mutableState.update {
            if (it.trial === opened.preview) it.copy(trial = null) else it
        }
    }

    private fun requireCurrent(daemon: IDaemonService) {
        if (!runtime.isCurrentAndNormal(daemon)) {
            throw RpcException(ErrorCode.DISCONNECTED, ProductRuntime.NEEDS_DAEMON)
        }
    }

    private suspend fun <P, R> call(daemon: IDaemonService, method: Method<P, R>, params: P, error: String): R =
        try {
            runtime.daemonCall(method, params, expectedDaemon = daemon)
        } catch (failure: RpcException) {
            if (runtime.isCurrentAndNormal(daemon)) runtime.reportError("$error：${failure.describe()}")
            throw failure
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

    private suspend fun readBaseline(daemon: IDaemonService? = DaemonRegistry.daemon()): Int? {
        runtime.state.display.baseDensity?.let { return it }
        if (daemon == null) {
            runtime.reportError(ProductRuntime.NEEDS_DAEMON)
            return null
        }
        return try {
            val baseline = withContext(Dispatchers.IO) {
                call(daemon, Methods.DisplayBaseline, DisplayBaselineParams(measure = true), "读取显示基准失败")
            }.density
            if (baseline > 0) return baseline
            runtime.reportError("daemon 返回的显示基准无效：$baseline")
            null
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Exception) {
            null
        }
    }

    private companion object {
        const val TAG = "DisplayOperations"

        val previewRefused = setOf(
            ErrorCode.BAD_REQUEST,
            ErrorCode.PERMISSION_DENIED,
            ErrorCode.UNAVAILABLE,
            ErrorCode.UNKNOWN_METHOD,
        )
    }
}
