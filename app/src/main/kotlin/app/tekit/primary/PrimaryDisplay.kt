package app.tekit.primary

import android.util.Log
import app.tekit.ipc.DaemonClient
import app.tekit.ipc.DaemonRegistry.Attachment
import app.tekit.protocol.DisplayBaselineParams
import app.tekit.protocol.DisplayDensityParams
import app.tekit.protocol.Method
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Runs display commands and takes back trials that a settings window cannot receive. */
internal class PrimaryDisplay(
    private val scope: CoroutineScope,
    private val trials: DisplayTrials,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val reportCancelFailure: (Exception) -> Unit = { failure ->
        Log.w("tekit-display", "could not cancel the display trial: ${failure.describe()}")
    },
) {
    constructor(
        scope: CoroutineScope,
        record: PrimaryState,
        daemonSession: PrimaryDaemonSession,
        reportError: (String, Attachment?) -> Unit,
    ) : this(
        scope,
        DisplayTrials(
            readySession = {
                daemonSession.readyAttachment()?.let { attachment ->
                    RpcDisplayTrialSession(attachment, daemonSession.clientFor(attachment), reportError)
                }
            },
            readDisplay = { record.state.display },
            updateDisplay = { update -> record.persist { it.copy(display = update(it.display)) } },
        ),
    )

    suspend fun baseline(generation: Long): DisplayBaseline? = withContext(io) { trials.baseline(generation) }

    suspend fun start(baseline: DisplayBaseline, targetDensity: Int): AppliedDisplayTrial {
        var applied: AppliedDisplayTrial? = null
        return try {
            withContext(io) {
                // Capture the acknowledged trial before crossing back to the window's dispatcher.
                trials.start(baseline, targetDensity).also { applied = it }
            }.also { currentCoroutineContext().ensureActive() }
        } catch (failure: CancellationException) {
            applied?.let(::cancelAbandonedTrial)
            throw failure
        }
    }

    /** Completes the selected command even if the window closes while the daemon replies. */
    suspend fun confirm(trial: AppliedDisplayTrial): Boolean =
        withContext(NonCancellable + io) { trials.confirm(trial) }

    suspend fun cancel(trial: AppliedDisplayTrial): Boolean =
        withContext(NonCancellable + io) { trials.cancel(trial) }

    fun cancelAbandonedTrial(trial: AppliedDisplayTrial) {
        scope.launch {
            try {
                cancel(trial)
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                reportCancelFailure(failure)
            }
        }
    }
}

private class RpcDisplayTrialSession(
    private val attachment: Attachment,
    private val client: DaemonClient,
    private val reportError: (String, Attachment?) -> Unit,
) : DisplayTrialSession {
    override val generation = attachment.generation
    override fun isCurrent(): Boolean = client.isAvailable()

    override suspend fun measureBaseline(): Int? {
        val density = try {
            call(Methods.DisplayBaseline, DisplayBaselineParams(measure = true), "读取显示基准失败").density
        } catch (_: RpcException) {
            return null
        }
        if (density > 0) return density
        reportError("daemon 返回的显示基准无效：$density", attachment)
        return null
    }

    override suspend fun tryDensity(targetDensity: Int): Int =
        call(Methods.DisplayTry, DisplayDensityParams(targetDensity), "调整显示密度失败").previousDensity

    override suspend fun confirm() = call(Methods.DisplayConfirm, Unit, "确认显示密度失败")

    override suspend fun cancel() = call(Methods.DisplayCancel, Unit, "取消显示密度调整失败")

    private suspend fun <P, R> call(method: Method<P, R>, params: P, error: String): R =
        try {
            client.call(method, params)
        } catch (failure: RpcException) {
            reportError("$error：${failure.describe()}", attachment)
            throw failure
        }
}
