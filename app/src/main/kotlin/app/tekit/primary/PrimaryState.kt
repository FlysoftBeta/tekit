package app.tekit.primary

import app.tekit.protocol.describe
import app.tekit.state.AppConfig
import app.tekit.state.AppState
import app.tekit.state.AppStateStore
import app.tekit.state.CompanionSetupIntent
import app.tekit.state.InvalidAppStateRecord
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext

/** Loads and writes the only persisted product record. The runtime publishes each write. */
internal class PrimaryState(
    private val store: AppStateStore,
    private val scope: CoroutineScope,
    private val readPublished: () -> AppState,
    private val publish: (AppState, Boolean) -> Unit,
    private val clearLoadError: (String) -> Unit = {},
    private val reportError: (String) -> Unit,
) {
    private data class LoadFailure(val message: String, val retryable: Boolean)

    private val stateLock = Any()
    private val startupLock = Any()
    private var onReady: (suspend () -> Unit)? = null
    private var loadAttempt = CompletableDeferred<LoadFailure?>()

    /** Whether the initial record has been loaded and published. */
    @Volatile
    var loaded = false
        private set

    val state: AppState get() = readPublished()

    /** Starts the initial load and registers [onReady] for the first successful publication. */
    fun start(onReady: suspend () -> Unit) {
        synchronized(startupLock) {
            if (this.onReady != null) return
            this.onReady = onReady
            launchLoad(loadAttempt, onReady)
        }
    }

    private fun launchLoad(
        attempt: CompletableDeferred<LoadFailure?>,
        onReady: suspend () -> Unit,
        previousError: String? = null,
    ) {
        val job = scope.launch {
            val initial = try {
                store.loadOrSeed(
                    AppState(
                        companionSetupIntent = CompanionSetupIntent.PENDING,
                        installerConfigPending = true,
                    ),
                )
            } catch (failure: RuntimeException) {
                val message = when (failure) {
                    is InvalidAppStateRecord -> checkNotNull(failure.message)
                    else -> "读取或初始化 ${AppStateStore.FILE_NAME} 失败：${failure.describe()}"
                }
                reportError(message)
                attempt.complete(LoadFailure(message, retryable = failure !is InvalidAppStateRecord))
                return@launch
            }
            synchronized(stateLock) {
                publish(initial, true)
                previousError?.let(clearLoadError)
                loaded = true
            }
            attempt.complete(null)
            onReady()
        }
        job.invokeOnCompletion { cause ->
            if (cause != null) attempt.completeExceptionally(cause)
        }
    }

    /** Waits for the current load attempt and returns its error, if any. */
    suspend fun awaitLoad(): String? = synchronized(startupLock) { loadAttempt }.await()?.message

    /** Settings can retry a transient load failure that was already complete when it arrived. */
    suspend fun awaitSettingsLoad(): String? {
        val (attempt, wasCompleted) = synchronized(startupLock) { loadAttempt to loadAttempt.isCompleted }
        val failure = attempt.await() ?: return null
        if (!wasCompleted || !failure.retryable) return failure.message
        coroutineContext.ensureActive()
        return synchronized(startupLock) {
            if (loadAttempt === attempt) {
                loadAttempt = CompletableDeferred()
                launchLoad(loadAttempt, checkNotNull(onReady), previousError = failure.message)
            }
            loadAttempt
        }.await()?.message
    }

    /**
     * On the caller's I/O context, settles pending installer preferences and returns whether a config
     * payload was used. A missing or ignored payload keeps the current config. Declining Companion
     * setup is saved in the same update regardless of the config payload.
     */
    suspend fun settleInstallerConfig(installCompanion: Boolean, decode: () -> AppConfig?): Boolean {
        if (awaitLoad() != null) return false
        val context = coroutineContext
        return synchronized(stateLock) {
            if (!state.installerConfigPending) return false
            val config = decode()
            context.ensureActive()
            persist { current ->
                val setupIntent = if (installCompanion) current.companionSetupIntent else CompanionSetupIntent.MANUAL_ONLY
                current.copy(
                    config = config ?: current.config,
                    companionSetupIntent = setupIntent,
                    installerConfigPending = false,
                )
            }
            config != null
        }
    }

    /** A configuration save settles the installer config in the same record update. */
    fun persistConfig(block: (AppConfig) -> AppConfig): AppState =
        persist { it.copy(config = block(it.config), installerConfigPending = false) }

    /** Serializes setup scheduling with intent updates. The action cannot suspend. */
    fun <T> withStateLock(action: () -> T): T = synchronized(stateLock, action)

    /** Persists and publishes under the same lock so a concurrent writer sees the latest record. */
    fun persist(block: (AppState) -> AppState): AppState =
        synchronized(stateLock) {
            check(loaded) { "产品记录未就绪" }
            val next = store.update(block)
            publish(next, false)
            next
        }
}
