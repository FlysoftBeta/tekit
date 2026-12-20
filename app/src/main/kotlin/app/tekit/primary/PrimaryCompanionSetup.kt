package app.tekit.primary

import android.util.Log
import app.tekit.ipc.DaemonRegistry.Attachment
import app.tekit.protocol.CompanionRemoveResult
import app.tekit.protocol.CompanionSetupResult
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import app.tekit.state.AppState
import app.tekit.state.AppStateStore
import app.tekit.state.CompanionSetupIntent
import java.util.concurrent.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch

/** Schedules Main User Companion setup on a verified Daemon session and handles removal. */
internal class PrimaryCompanionSetup(
    private val scope: CoroutineScope,
    private val record: PrimaryState,
    private val daemonSession: PrimaryDaemonSession,
    private val reportError: (String, Attachment?) -> Unit,
) {
    // Covered by the record lock together with the persisted setup intent.
    private var requested = false
    private var setupJob: Job? = null

    fun onDaemonReady(attachment: Attachment) {
        val operation = record.withStateLock {
            if (daemonSession.readyAttachment() !== attachment || setupJob?.isCompleted == false) {
                return@withStateLock null
            }
            if (!CompanionSetupTrigger.shouldRequest(record.state.companionSetupIntent, requested)) {
                return@withStateLock null
            }
            requested = true
            scope.launch(start = CoroutineStart.LAZY) {
                runSetup(attachment)?.let { message ->
                    Log.w(TAG, message)
                    reportError(message, attachment)
                }
            }.also { setupJob = it }
        }
        operation?.start()
    }

    /** Saves the setup intent and returns a failure message, or null after setup completes. */
    suspend fun retry(): String? {
        val operation = try {
            record.withStateLock {
                val attachment = daemonSession.requireReadyAttachment()
                if (setupJob?.isCompleted == false) {
                    throw RpcException(ErrorCode.UNAVAILABLE, "域外 Companion 设置正在进行")
                }
                try {
                    record.persist(CompanionSetupTrigger::retry)
                } catch (failure: RuntimeException) {
                    throw RpcException(ErrorCode.IO_ERROR, "保存状态失败", failure)
                }
                requested = true
                scope.async(start = CoroutineStart.LAZY) { runSetup(attachment) }.also { setupJob = it }
            }
        } catch (failure: RpcException) {
            return failure.describe()
        }
        // The accepted operation belongs to the App even if the UI stops waiting.
        operation.start()
        return operation.await()
    }

    /** Saves manual-only setup before requesting removal on the selected attachment. */
    suspend fun remove(): CompanionRemoveResult {
        val rpc = daemonSession.requireReadyClient()
        return CompanionRemoval.afterDisablingAutomaticSetup(
            disableAutomaticSetup = { record.persist(CompanionRemoval::manualSetupOnly) },
            call = {
                if (record.withStateLock { setupJob?.isCompleted == false }) {
                    throw RpcException(
                        ErrorCode.UNAVAILABLE,
                        "域外 Companion 正在设置，请在设置结束后重试移除",
                    )
                }
                rpc.call(Methods.CompanionRemove, Unit, COMPANION_REMOVE_TIMEOUT_MS)
            },
        )
    }

    private suspend fun runSetup(attachment: Attachment): String? {
        val result = try {
            daemonSession.clientFor(attachment).call(Methods.CompanionSetup, Unit, COMPANION_SETUP_TIMEOUT_MS)
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            return "域外 Companion 设置失败：${failure.describe()}"
        }
        CompanionSetupTrigger.resultMessage(result)?.let { return it }
        return record.withStateLock {
            if (daemonSession.readyAttachment() !== attachment) {
                return@withStateLock "daemon 连接已变化，无法确认域外 Companion 设置"
            }
            try {
                record.persist { CompanionSetupTrigger.afterResult(it, result) }
                null
            } catch (failure: RuntimeException) {
                "保存状态失败：${failure.describe()}"
            }
        }
    }

    private companion object {
        const val TAG = "PrimaryCompanionSetup"
        // Covers the daemon's main Companion install and its post-install ensure pass.
        const val COMPANION_SETUP_TIMEOUT_MS = 600_000L
        // Covers the exclusive wait, the uninstall observer and the package readback.
        const val COMPANION_REMOVE_TIMEOUT_MS = 90_000L
    }
}

/**
 * Gating and state transitions of the Primary's `companion.setup` intent.
 *
 * [CompanionSetupIntent.PENDING] records that the main Companion setup is owed. The Primary
 * can request setup automatically after a successful handshake if this process has yet to request
 * setup. An empty failure list records DONE, while a failed or uncertain reply keeps PENDING for
 * the next process or an explicit retry. A fresh install is seeded PENDING. The current schema
 * supplies DONE when the field is absent.
 */
internal object CompanionSetupTrigger {
    /** Loads the Primary's record, seeding PENDING on first install before installer appConfig. */
    fun loadOrSeedFreshInstall(store: AppStateStore): AppState =
        store.loadOrSeed(AppState(companionSetupIntent = CompanionSetupIntent.PENDING))

    fun shouldRequest(
        intent: CompanionSetupIntent,
        alreadyRequested: Boolean,
    ): Boolean =
        intent == CompanionSetupIntent.PENDING && !alreadyRequested

    /** The record after an explicit retry: the setup is owed again. */
    fun retry(state: AppState): AppState =
        state.copy(companionSetupIntent = CompanionSetupIntent.PENDING)

    /**
     * The intent after a setup reply. An empty failure list records DONE from PENDING; a failed or
     * uncertain reply leaves the intent unchanged.
     */
    fun afterResult(
        current: CompanionSetupIntent,
        result: CompanionSetupResult?,
    ): CompanionSetupIntent =
        if (result != null && result.failures.isEmpty() && current == CompanionSetupIntent.PENDING) {
            CompanionSetupIntent.DONE
        } else {
            current
        }

    /** The record after a setup reply; see [afterResult]. */
    fun afterResult(state: AppState, result: CompanionSetupResult?): AppState =
        state.copy(companionSetupIntent = afterResult(state.companionSetupIntent, result))

    /** The message for a result with failed items, or null when the operation succeeded. */
    fun resultMessage(result: CompanionSetupResult): String? =
        if (result.failures.isEmpty()) {
            null
        } else {
            "域外 Companion 设置未完成，${result.failures.size} 项失败：" +
                result.failures.joinToString("；") {
                    "${it.error.code.name}：${it.error.message}"
                }
        }
}

/** The App-side intent sequence of the main-user Companion removal. */
internal object CompanionRemoval {
    /** The setup intent written when the user confirms the removal request. */
    fun manualSetupOnly(state: AppState): AppState =
        state.copy(companionSetupIntent = CompanionSetupIntent.MANUAL_ONLY)

    /**
     * Persists manual-only setup before calling the daemon. The user's setup choice is independent
     * of the outcome of removal.
     */
    suspend fun <R> afterDisablingAutomaticSetup(
        disableAutomaticSetup: suspend () -> Unit,
        call: suspend () -> R,
    ): R {
        disableAutomaticSetup()
        return call()
    }
}
