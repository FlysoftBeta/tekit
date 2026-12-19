package app.tekit.primary

import android.util.Log
import app.tekit.DaemonRegistry.Attachment
import app.tekit.PrimaryDaemonSession
import app.tekit.ProductRuntime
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Schedules main-user Companion setup on the handshake that verified its daemon connection. */
internal class PrimaryCompanionSetup(
    private val scope: CoroutineScope,
    private val record: PrimaryState,
    private val daemonSession: PrimaryDaemonSession,
    private val reportError: (String, Attachment?) -> Unit,
) {
    // Covered by the record lock together with the persisted setup intent.
    private var requested = false
    private var setupJob: Job? = null

    fun onDaemonReady(attachment: Attachment) = record.withStateLock {
        if (daemonSession.readyAttachment() !== attachment || setupJob?.isActive == true) return@withStateLock
        if (!CompanionSetupTrigger.shouldRequest(record.state.companionSetupIntent, requested)) return@withStateLock
        requested = true
        setupJob = scope.launch { runSetup(attachment) }
    }

    /** Returns whether a successful handshake scheduled setup. */
    suspend fun retry(): Boolean {
        if (!daemonSession.attached) {
            reportError("daemon 未连接，无法重试主侧 Companion 设置", null)
            return false
        }
        val intentSaved = record.withStateLock {
            if (setupJob?.isActive == true) {
                reportError("主侧 Companion 设置正在进行", null)
                return@withStateLock false
            }
            try {
                record.persist(CompanionSetupTrigger::retry)
            } catch (failure: RuntimeException) {
                reportError("保存状态失败：${failure.describe()}", null)
                return@withStateLock false
            }
            requested = false
            true
        }
        if (!intentSaved) return false
        val attempt = daemonSession.retry()
        attempt?.join()
        // The retry can join a handshake that already checked the setup intent.
        if (attempt != null && daemonSession.readyAttachment() != null &&
            CompanionSetupTrigger.retryNeedsHandshake(setupRequested())
        ) {
            daemonSession.retry()?.join()
        }
        return setupRequested()
    }

    /** Saves manual-only setup before requesting removal on the selected attachment. */
    suspend fun remove(): CompanionRemoveResult {
        val attachment = daemonSession.readyAttachment()
            ?: throw RpcException(ErrorCode.UNAVAILABLE, ProductRuntime.NEEDS_DAEMON)
        val rpc = daemonSession.clientFor(attachment)
        return CompanionRemoval.afterDisablingAutomaticSetup(
            disableAutomaticSetup = { record.persist(CompanionRemoval::manualSetupOnly) },
            call = {
                if (record.withStateLock { setupJob?.isActive == true }) {
                    throw RpcException(
                        ErrorCode.UNAVAILABLE,
                        "主侧 Companion 正在设置，请在设置结束后重试移除",
                    )
                }
                rpc.call(Methods.CompanionRemove, Unit, COMPANION_REMOVE_TIMEOUT_MS)
            },
        )
    }

    private fun setupRequested(): Boolean = record.withStateLock { requested }

    private suspend fun runSetup(attachment: Attachment) {
        val result = try {
            daemonSession.clientFor(attachment).call(Methods.CompanionSetup, Unit, COMPANION_SETUP_TIMEOUT_MS)
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            Log.w(TAG, "companion setup failed: ${failure.describe()}", failure)
            reportError("主侧 Companion 设置失败：${failure.describe()}", attachment)
            return
        }
        val message = CompanionSetupTrigger.resultMessage(result)
        if (message != null) {
            Log.w(TAG, "companion setup incomplete: $message")
            reportError(message, attachment)
            return
        }
        record.withStateLock {
            if (daemonSession.readyAttachment() !== attachment) return@withStateLock
            try {
                record.persist { CompanionSetupTrigger.afterResult(it, result) }
            } catch (failure: RuntimeException) {
                reportError("保存状态失败：${failure.describe()}", attachment)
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
 * requests the operation once per process after a successful handshake while the intent is
 * PENDING; an empty failure list records DONE, while a failed or uncertain reply keeps PENDING and
 * is not retried automatically in the same process. A fresh install is seeded PENDING; records
 * from an earlier schema and records without the field decode as DONE.
 */
internal object CompanionSetupTrigger {
    /** The record of a fresh install, seeded before the installer appConfig can write the file. */
    fun freshInstallState(): AppState =
        AppState().copy(companionSetupIntent = CompanionSetupIntent.PENDING)

    /**
     * Loads the Primary's record, or writes and returns the fresh-install one when it is missing.
     * An existing record is loaded and returned unchanged.
     */
    fun loadOrSeedFreshInstall(store: AppStateStore): AppState =
        store.loadOrSeed(freshInstallState(), requireValid = true)

    fun shouldRequest(
        intent: CompanionSetupIntent,
        alreadyRequested: Boolean,
    ): Boolean =
        intent == CompanionSetupIntent.PENDING && !alreadyRequested

    /** The record after an explicit retry: the setup is owed again. */
    fun retry(state: AppState): AppState =
        state.copy(companionSetupIntent = CompanionSetupIntent.PENDING)

    /**
     * Whether an explicit retry still needs a handshake. The setup is requested only by a
     * handshake whose policy push and permission read succeeded, so a retry that waited for an
     * existing handshake runs one itself when that handshake did not request the setup.
     */
    fun retryNeedsHandshake(setupRequested: Boolean): Boolean = !setupRequested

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
            "主侧 Companion 设置未完成，${result.failures.size} 项失败：" +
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
