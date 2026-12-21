package app.tekit.primary

import android.util.Log
import app.tekit.ipc.DaemonRegistry.Attachment
import app.tekit.protocol.CompanionRemoveResult
import app.tekit.protocol.CompanionSetupResult
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import app.tekit.sharing.CompanionSession
import app.tekit.state.AppState
import app.tekit.state.CompanionSetupIntent
import app.tekit.state.DockOpenMode
import java.io.IOException
import java.util.concurrent.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch

internal enum class CompanionOperation { SETUP, REMOVE }

internal class CompanionRemovalRecordWriteException(cause: RuntimeException) :
    Exception("Could not save the confirmed Companion removal", cause)

/** Owns Main User Companion setup, removal and the installation record. */
internal class PrimaryCompanionSetup(
    private val scope: CoroutineScope,
    private val record: PrimaryState,
    private val daemonSession: PrimaryDaemonSession,
    private val companionSession: StateFlow<CompanionSession?>,
    private val reportError: (String, Attachment?) -> Unit,
) {
    // The record lock covers operation admission and connection observations.
    private var requested = false
    private var removedCompanionSessionId: Long? = null
    private var companionObservedAfterRemoval = false
    private val mutableOperation = MutableStateFlow<CompanionOperation?>(null)
    val operation: StateFlow<CompanionOperation?> = mutableOperation.asStateFlow()
    private val connectionOffers = Channel<Long>()

    /** One offer to a waiting Settings window. Without a receiver the offer expires. */
    val automaticConnectionOffers = connectionOffers.receiveAsFlow()

    val canConnectAfterSetup: Boolean
        get() = record.state.companionInstalled && companionSession.value == null && operation.value == null

    fun canConnectAfterAutomaticSetup(generation: Long): Boolean =
        canConnectAfterSetup && record.state.companionSetupIntent == CompanionSetupIntent.DONE &&
            daemonSession.hasLiveReadyAttachment() && daemonSession.readyAttachment()?.generation == generation

    /** Called after Primary publishes its settled configuration. */
    fun observeConnection() {
        scope.launch {
            companionSession.map { it?.id }.distinctUntilChanged().collectLatest { sessionId ->
                if (sessionId != null) confirmInstallation(sessionId)
            }
        }
    }

    private suspend fun confirmInstallation(sessionId: Long) {
        var reportedFailure = false
        while (true) {
            try {
                record.withStateLock {
                    // A session can change while the observer is waiting for the record lock.
                    if (companionSession.value?.id == sessionId && sessionId != removedCompanionSessionId) {
                        companionObservedAfterRemoval = true
                        if (!record.state.companionInstalled) {
                            record.persist { it.copy(companionInstalled = true) }
                        }
                    }
                }
                return
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: RuntimeException) {
                if (!reportedFailure) {
                    reportError("保存域外 Companion 安装状态失败：${failure.describe()}", null)
                    reportedFailure = true
                }
                if (failure.cause !is IOException) return
            }
            delay(INSTALLATION_OBSERVATION_RETRY_MS)
        }
    }

    /** Reserves the operation under the record lock before the lazy job can start. */
    private fun <T : Job> T.reserve(kind: CompanionOperation, onSuccess: () -> Unit = {}): T = apply {
        mutableOperation.value = kind
        // Only this completion handler releases the reservation. Until then, admission rejects
        // a replacement. The handler also runs if cancellation prevents the job from starting.
        invokeOnCompletion { failure ->
            record.withStateLock {
                mutableOperation.value = null
                if (failure == null) onSuccess()
            }
        }
    }

    fun onDaemonReady(attachment: Attachment) {
        val job = record.withStateLock {
            if (daemonSession.readyAttachment() !== attachment || operation.value != null) {
                return@withStateLock null
            }
            if (!CompanionSetupTrigger.shouldRequest(record.state.companionSetupIntent, requested)) {
                return@withStateLock null
            }
            requested = true
            val firstInstallationAtAdmission = awaitsFirstInstallation()
            var confirmedFirstInstallation = false
            scope.launch(start = CoroutineStart.LAZY) {
                runSetup(attachment) { confirmedFirstInstallation = firstInstallationAtAdmission }?.let { message ->
                    Log.w(TAG, message)
                    reportError(message, attachment)
                }
            }.reserve(CompanionOperation.SETUP) {
                if (confirmedFirstInstallation && canConnectAfterAutomaticSetup(attachment.generation)) {
                    connectionOffers.trySend(attachment.generation)
                }
            }
        }
        job?.start()
    }

    /** Saves the setup intent and returns a failure message, or null after setup completes. */
    suspend fun retry(): String? {
        val setup = try {
            record.withStateLock {
                val attachment = daemonSession.requireReadyAttachment()
                when (operation.value) {
                    CompanionOperation.SETUP -> throw RpcException(ErrorCode.UNAVAILABLE, "域外 Companion 设置正在进行")
                    CompanionOperation.REMOVE -> throw RpcException(
                        ErrorCode.UNAVAILABLE,
                        "域外 Companion 移除正在进行，请在移除结束后重试设置",
                    )
                    null -> Unit
                }
                try {
                    record.persist(CompanionSetupTrigger::retry)
                } catch (failure: RuntimeException) {
                    throw RpcException(ErrorCode.IO_ERROR, "保存状态失败", failure)
                }
                requested = true
                scope.async(start = CoroutineStart.LAZY) { runSetup(attachment) }
                    .reserve(CompanionOperation.SETUP)
            }
        } catch (failure: RpcException) {
            return failure.describe()
        }
        // The accepted operation belongs to the App even if the UI stops waiting.
        setup.start()
        return setup.await()
    }

    /** Saves manual-only setup before dispatch and records confirmed removal before returning. */
    suspend fun remove(): CompanionRemoveResult {
        val removal = record.withStateLock {
            val attachment = daemonSession.requireReadyAttachment()
            val running = operation.value
            if (running == CompanionOperation.REMOVE) {
                throw RpcException(ErrorCode.UNAVAILABLE, "域外 Companion 移除正在进行")
            }
            record.persist { it.copy(companionSetupIntent = CompanionSetupIntent.MANUAL_ONLY) }
            if (running == CompanionOperation.SETUP) {
                throw RpcException(ErrorCode.UNAVAILABLE, "域外 Companion 正在设置，请在设置结束后重试移除")
            }
            scope.async(start = CoroutineStart.LAZY) {
                runRemoval(attachment)
            }.reserve(CompanionOperation.REMOVE)
        }
        removal.start()
        return removal.await()
    }

    private suspend fun runRemoval(attachment: Attachment): CompanionRemoveResult {
        val result = daemonSession.clientFor(attachment).call(Methods.CompanionRemove, Unit, COMPANION_REMOVE_TIMEOUT_MS)
        if (result.failures.isEmpty()) saveConfirmedRemoval()
        return result
    }

    private suspend fun saveConfirmedRemoval() {
        record.withStateLock {
            // Binder death may arrive after the package manager confirms removal.
            removedCompanionSessionId = companionSession.value?.id
            companionObservedAfterRemoval = false
        }
        try {
            retryConfirmedRecordWrite {
                record.withStateLock {
                    // A new verified peer confirms installation even if it disconnects during a retry.
                    val sessionId = companionSession.value?.id
                    if (sessionId != null && sessionId != removedCompanionSessionId) {
                        companionObservedAfterRemoval = true
                    }
                    record.persist {
                        val modeAfterRemoval = if (it.dockOpenMode == DockOpenMode.HOME) DockOpenMode.OFF else it.dockOpenMode
                        it.copy(
                            companionInstalled = companionObservedAfterRemoval,
                            dockOpenMode = modeAfterRemoval,
                        )
                    }
                }
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: RuntimeException) {
            throw CompanionRemovalRecordWriteException(failure)
        }
    }

    private fun awaitsFirstInstallation(): Boolean =
        record.state.companionSetupIntent == CompanionSetupIntent.PENDING &&
            !record.state.companionInstalled && companionSession.value == null

    private suspend fun runSetup(attachment: Attachment, onFirstInstallation: (() -> Unit)? = null): String? {
        val result = try {
            daemonSession.clientFor(attachment).call(Methods.CompanionSetup, Unit, COMPANION_SETUP_TIMEOUT_MS)
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            return "域外 Companion 设置失败：${failure.describe()}"
        }
        val setupFailure = CompanionSetupTrigger.resultMessage(result)
        if (!result.installationConfirmed) return setupFailure
        return try {
            retryConfirmedRecordWrite {
                record.withStateLock {
                    if (daemonSession.readyAttachment() !== attachment) {
                        return@withStateLock setupFailure ?: "daemon 连接已变化，无法确认域外 Companion 设置"
                    }
                    val onConfirmed = onFirstInstallation?.takeIf { setupFailure == null && awaitsFirstInstallation() }
                    if (setupFailure == null || !record.state.companionInstalled) {
                        record.persist { CompanionSetupTrigger.afterResult(it, result) }
                    }
                    onConfirmed?.invoke()
                    setupFailure
                }
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: RuntimeException) {
            if (setupFailure == null) {
                "保存已确认的域外 Companion 设置结果失败：${failure.describe()}"
            } else {
                "$setupFailure；保存域外 Companion 安装状态失败：${failure.describe()}"
            }
        }
    }

    private suspend fun <T> retryConfirmedRecordWrite(write: () -> T): T {
        repeat(CONFIRMED_RECORD_RETRIES) {
            try {
                return write()
            } catch (failure: RuntimeException) {
                if (failure is CancellationException || failure.cause !is IOException) throw failure
            }
            delay(CONFIRMED_RECORD_RETRY_MS)
        }
        return write()
    }

    private companion object {
        const val TAG = "PrimaryCompanionSetup"
        const val INSTALLATION_OBSERVATION_RETRY_MS = 5_000L
        const val CONFIRMED_RECORD_RETRIES = 2
        const val CONFIRMED_RECORD_RETRY_MS = 1_000L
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
 * setup. Saving a confirmed setup changes PENDING to DONE, while a failed or uncertain reply
 * keeps PENDING for the next process or an explicit retry.
 */
internal object CompanionSetupTrigger {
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

    /** A positive installation observation updates the record independently of setup completion. */
    fun afterResult(state: AppState, result: CompanionSetupResult?): AppState =
        if (result?.installationConfirmed == true) {
            state.copy(
                companionSetupIntent = afterResult(state.companionSetupIntent, result),
                companionInstalled = true,
            )
        } else {
            state
        }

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
