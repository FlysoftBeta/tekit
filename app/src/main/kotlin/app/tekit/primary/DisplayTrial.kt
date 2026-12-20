package app.tekit.primary

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.state.DisplayState
import app.tekit.state.DisplayTrialState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class DisplayBaseline(val density: Int, val generation: Long)

internal class AppliedDisplayTrial(
    val baseline: DisplayBaseline,
    val targetDensity: Int,
    val previousDensity: Int,
)

internal class DisplayTrialCleanupException(
    val startFailure: Exception,
    val cleanupFailure: Exception,
) : Exception(startFailure.message, startFailure)

/** Commands pinned to a single ready Primary attachment. */
internal interface DisplayTrialSession {
    val generation: Long
    fun isCurrent(): Boolean
    suspend fun measureBaseline(): Int?
    suspend fun tryDensity(targetDensity: Int): Int
    suspend fun confirm()
    suspend fun cancel()
}

/** Coordinates the saved display record with the daemon's density trial. */
internal class DisplayTrials(
    private val readySession: () -> DisplayTrialSession?,
    private val readDisplay: () -> DisplayState,
    private val updateDisplay: ((DisplayState) -> DisplayState) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private class OpenTrial(val trial: AppliedDisplayTrial, val session: DisplayTrialSession)

    private val commands = Mutex()
    private var openTrial: OpenTrial? = null

    suspend fun baseline(generation: Long): DisplayBaseline? {
        val session = readySession()?.takeIf { it.generation == generation } ?: return null
        val density = readDisplay().baseDensity ?: session.measureBaseline() ?: return null
        return DisplayBaseline(density, generation).takeIf { session.isCurrent() }
    }

    suspend fun start(baseline: DisplayBaseline, targetDensity: Int): AppliedDisplayTrial =
        commands.withLock {
            currentCoroutineContext().ensureActive()
            val session = readySession()?.takeIf { it.generation == baseline.generation }
                ?: throw disconnected()
            val trial = DisplayTrialState(density = targetDensity, startedAt = now())
            updateDisplay {
                it.copy(baseDensity = baseline.density, targetDensity = targetDensity, trial = trial)
            }
            openTrial = null
            val previousDensity = try {
                // Wait for the bounded RPC reply so a closed window can still roll back a known trial.
                withContext(NonCancellable) { session.tryDensity(targetDensity) }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                if (failure !is RpcException || !failure.code.mayHaveExecuted) {
                    try {
                        clearRecord()
                    } catch (cleanupFailure: Exception) {
                        throw DisplayTrialCleanupException(failure, cleanupFailure)
                    }
                }
                throw failure
            }
            if (!session.isCurrent()) throw disconnected()
            AppliedDisplayTrial(baseline, targetDensity, previousDensity).also {
                openTrial = OpenTrial(it, session)
            }
        }

    suspend fun confirm(trial: AppliedDisplayTrial): Boolean =
        finish(trial) { session ->
            session.confirm()
            updateDisplay { it.copy(trial = null) }
        }

    suspend fun cancel(trial: AppliedDisplayTrial): Boolean =
        finish(trial) { session ->
            session.cancel()
            clearRecord()
        }

    private fun clearRecord() = updateDisplay { it.copy(targetDensity = null, trial = null) }

    private suspend fun finish(
        trial: AppliedDisplayTrial,
        action: suspend (DisplayTrialSession) -> Unit,
    ): Boolean = commands.withLock {
        val open = openTrial?.takeIf { it.trial === trial } ?: return@withLock false
        openTrial = null
        action(open.session)
        true
    }

    private fun disconnected() =
        RpcException(ErrorCode.DISCONNECTED, "显示密度试调的 Daemon 会话已更换")
}
