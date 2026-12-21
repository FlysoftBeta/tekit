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
import app.tekit.sharing.PrimarySharingView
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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class CompanionOperation { SETUP, REMOVE }

internal sealed interface CompanionSetupCompletion {
    data class Completed(val connectionOffer: PrimarySharingView?) : CompanionSetupCompletion
    data class Failed(val message: String) : CompanionSetupCompletion
}

internal sealed interface CompanionRemovalCompletion {
    data object Removed : CompanionRemovalCompletion
    data class RemovedWithUnsavedRecord(val failure: RuntimeException) : CompanionRemovalCompletion

    data class Incomplete(val reply: CompanionRemoveResult) : CompanionRemovalCompletion {
        val unconfirmed = reply.failures.any { it.error.code == ErrorCode.TIMEOUT }
    }

    data class Failed(val failure: Exception) : CompanionRemovalCompletion {
        val unconfirmed = failure is RpcException &&
            (failure.code.mayHaveExecuted || failure.code == ErrorCode.PROTOCOL)
    }
}

/** Owns Main User Companion setup, removal and the installation record. */
internal class PrimaryCompanionSetup(
    private val scope: CoroutineScope,
    private val record: PrimaryState,
    private val daemonSession: PrimaryDaemonSession,
    private val companionSession: StateFlow<CompanionSession?>,
    private val reportError: (String, Attachment?) -> Unit,
    private val readSharing: () -> PrimarySharingView,
    private val lastSessionId: () -> Long,
) {
    // The record lock covers operation admission and connection observations.
    private var requested = false
    private var removedCompanionSessionId: Long? = null
    private var companionObservedAfterRemoval = false
    // The candidate's identity ties an offer to the operation that reserved it.
    private class ConnectionCandidate(val lastSessionId: Long)
    // The foreground window checks the published candidate without waiting for disk writes.
    @Volatile
    private var latestConnectionCandidate: ConnectionCandidate? = null
    private class InstallationRead(val attachment: Attachment, val lastSessionId: Long)
    private var installationRead: InstallationRead? = null
    private val mutableOperation = MutableStateFlow<CompanionOperation?>(null)
    val operation: StateFlow<CompanionOperation?> = mutableOperation.asStateFlow()
    private val handoffCandidates = Channel<ConnectionCandidate>()
    private val workerContext = scope.coroutineContext.minusKey(Job)

    /** One offer to a waiting Settings window. Without a receiver the offer expires. */
    fun automaticConnectionOffers(windowEligible: () -> Boolean): Flow<PrimarySharingView> =
        handoffCandidates.receiveAsFlow().mapNotNull { connectionAfterSetup(it, windowEligible) }

    private fun connectionCandidate(): ConnectionCandidate? {
        val lastPeer = lastSessionId()
        return if (companionSession.value == null) ConnectionCandidate(lastPeer) else null
    }

    private fun canOfferConnection(candidate: ConnectionCandidate): Boolean {
        val state = record.state
        return state.companionInstalled && state.companionSetupIntent == CompanionSetupIntent.DONE &&
            operation.value == null && companionSession.value == null &&
            lastSessionId() == candidate.lastSessionId && latestConnectionCandidate === candidate
    }

    private suspend fun connectionAfterSetup(
        candidate: ConnectionCandidate,
        windowEligible: () -> Boolean,
    ): PrimarySharingView? {
        if (!windowEligible() || !canOfferConnection(candidate)) return null
        val sharing = withContext(workerContext) { readSharing() }
        currentCoroutineContext().ensureActive()
        return sharing.takeIf {
            it == PrimarySharingView.Inactive && windowEligible() && canOfferConnection(candidate)
        }
    }

    /** Called after Primary publishes its settled configuration. */
    fun observeConnection() {
        scope.launch {
            companionSession.map { it?.id }.distinctUntilChanged().collectLatest { sessionId ->
                if (sessionId != null) {
                    record.withStateLock { installationRead = null }
                    confirmInstallation(sessionId)
                }
            }
        }
    }

    /** Samples Android's installation state when no operation or live peer supplies newer evidence. */
    fun refreshInstallation() {
        scope.launch {
            val read = record.withStateLock {
                val attachment = daemonSession.readyAttachment() ?: return@withStateLock null
                if (installationRead?.attachment === attachment || !canReadInstallation(attachment)) {
                    return@withStateLock null
                }
                InstallationRead(attachment, lastSessionId()).also { installationRead = it }
            } ?: return@launch
            try {
                val installed = try {
                    daemonSession.clientFor(read.attachment).call(Methods.CompanionInstalled, Unit)
                } catch (_: RpcException) {
                    // An unavailable read supplies no installation evidence.
                    return@launch
                }
                record.withStateLock {
                    if (installationRead !== read || !canReadInstallation(read.attachment) ||
                        read.lastSessionId != lastSessionId()
                    ) return@withStateLock
                    if (!installed) latestConnectionCandidate = null
                    val state = record.state
                    val dockMode = if (!installed && state.dockOpenMode == DockOpenMode.HOME) {
                        DockOpenMode.OFF
                    } else {
                        state.dockOpenMode
                    }
                    val next = state.copy(companionInstalled = installed, dockOpenMode = dockMode)
                    if (next != state) record.persist { next }
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: RuntimeException) {
                reportError("保存域外 Companion 安装状态失败：${failure.describe()}", read.attachment)
            } finally {
                record.withStateLock { if (installationRead === read) installationRead = null }
            }
        }
    }

    private fun canReadInstallation(attachment: Attachment): Boolean =
        operation.value == null && companionSession.value == null &&
            daemonSession.hasLiveReadyAttachment() && daemonSession.readyAttachment() === attachment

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
    private fun <T : Job> T.reserve(
        kind: CompanionOperation,
        connectionCandidate: ConnectionCandidate? = null,
        onSuccess: () -> Unit = {},
    ): T = apply {
        installationRead = null
        latestConnectionCandidate = connectionCandidate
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
            val candidate = connectionCandidate()?.takeIf { awaitsFirstInstallation() }
            var confirmedFirstInstallation = false
            scope.launch(start = CoroutineStart.LAZY) {
                runSetup(attachment) { confirmedFirstInstallation = true }?.let { message ->
                    Log.w(TAG, message)
                    reportError(message, attachment)
                }
            }.reserve(CompanionOperation.SETUP, candidate) {
                if (confirmedFirstInstallation && candidate != null && canOfferConnection(candidate)) {
                    handoffCandidates.trySend(candidate)
                }
            }
        }
        job?.start()
    }

    /** Runs the requested setup and offers a connection to the requesting window when eligible. */
    suspend fun retry(
        onInstalled: () -> Unit = {},
        windowEligible: () -> Boolean = { false },
    ): CompanionSetupCompletion {
        val (setup, candidate) = try {
            withContext(workerContext) {
                val admitted = record.withStateLock {
                    val attachment = daemonSession.requireReadyAttachment()
                    when (operation.value) {
                        CompanionOperation.SETUP -> throw RpcException(ErrorCode.UNAVAILABLE, "域外 Companion 设置正在进行")
                        CompanionOperation.REMOVE -> throw RpcException(
                            ErrorCode.UNAVAILABLE,
                            "域外 Companion 移除正在进行，请在移除结束后重试设置",
                        )
                        null -> Unit
                    }
                    val candidate = connectionCandidate()
                    try {
                        record.persist(CompanionSetupTrigger::retry)
                    } catch (failure: RuntimeException) {
                        throw RpcException(ErrorCode.IO_ERROR, "保存状态失败", failure)
                    }
                    requested = true
                    val setup = scope.async(start = CoroutineStart.LAZY) { runSetup(attachment) }
                        .reserve(CompanionOperation.SETUP, candidate)
                    setup to candidate
                }
                // The accepted operation belongs to the App even if the UI stops waiting.
                admitted.first.start()
                admitted
            }
        } catch (failure: RpcException) {
            return CompanionSetupCompletion.Failed(failure.describe())
        }
        val failure = setup.await()
        currentCoroutineContext().ensureActive()
        if (failure != null) return CompanionSetupCompletion.Failed(failure)
        onInstalled()
        return CompanionSetupCompletion.Completed(candidate?.let { connectionAfterSetup(it, windowEligible) })
    }

    /** Saves manual-only setup before dispatch and records confirmed removal before returning. */
    suspend fun remove(): CompanionRemovalCompletion =
        try {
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
            removal.await()
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            CompanionRemovalCompletion.Failed(failure)
        }

    private suspend fun runRemoval(attachment: Attachment): CompanionRemovalCompletion {
        val reply = daemonSession.clientFor(attachment).call(Methods.CompanionRemove, Unit, COMPANION_REMOVE_TIMEOUT_MS)
        return if (reply.failures.isEmpty()) {
            saveConfirmedRemoval()
        } else {
            CompanionRemovalCompletion.Incomplete(reply)
        }
    }

    private suspend fun saveConfirmedRemoval(): CompanionRemovalCompletion {
        record.withStateLock {
            // Binder death may arrive after the package manager confirms removal.
            removedCompanionSessionId = companionSession.value?.id
            companionObservedAfterRemoval = false
        }
        return try {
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
            CompanionRemovalCompletion.Removed
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: RuntimeException) {
            CompanionRemovalCompletion.RemovedWithUnsavedRecord(failure)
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
        const val COMPANION_REMOVE_TIMEOUT_MS = 120_000L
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
