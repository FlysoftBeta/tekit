package app.tekit.primary

import app.tekit.protocol.describe
import app.tekit.state.AppConfig
import app.tekit.state.AppState
import app.tekit.state.AppStateStore
import app.tekit.state.CompanionSetupIntent
import app.tekit.state.InstallerAppConfig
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
    private val reportError: (String) -> Unit,
) {
    private val stateLock = Any()
    private val startupLock = Any()
    private var started = false
    private var stateExistedAtStart = false
    private var configSaved = false
    private val initialLoad = CompletableDeferred<String?>()

    /** Whether the initial record has been loaded and published. */
    @Volatile
    var loaded = false
        private set

    val state: AppState get() = readPublished()

    /** Starts one initial load and calls [onReady] after successful publication. */
    fun start(onReady: () -> Unit) {
        synchronized(startupLock) {
            if (started) return
            started = true
        }
        val job = scope.launch {
            val initial = try {
                store.loadOrSeed(AppState(companionSetupIntent = CompanionSetupIntent.PENDING))
            } catch (failure: RuntimeException) {
                val message = when (failure) {
                    is InvalidAppStateRecord -> checkNotNull(failure.message)
                    else -> "读取或初始化 ${AppStateStore.FILE_NAME} 失败：${failure.describe()}"
                }
                reportError(message)
                initialLoad.complete(message)
                return@launch
            }
            synchronized(stateLock) {
                stateExistedAtStart = !initial.created
                publish(initial.state, true)
                loaded = true
            }
            initialLoad.complete(null)
            onReady()
        }
        job.invokeOnCompletion { cause ->
            if (cause != null) initialLoad.completeExceptionally(cause)
        }
    }

    /** Returns the load error, if any, after the initial load finishes. */
    suspend fun awaitLoad(): String? = initialLoad.await()

    /** Waits for initial loading, then saves and publishes an eligible config on the caller's I/O context. */
    suspend fun saveInstallerConfigIfEligible(decode: () -> AppConfig?): Boolean {
        if (awaitLoad() != null) return false
        val context = coroutineContext
        return synchronized(stateLock) {
            if (!InstallerAppConfig.shouldApply(stateExistedAtStart, configSaved)) return false
            val config = decode() ?: return false
            context.ensureActive()
            persistConfig { config }
            true
        }
    }

    /** An explicit configuration save settles the installer config for this process. */
    fun persistConfig(block: (AppConfig) -> AppConfig): AppState =
        synchronized(stateLock) {
            val next = persist { it.copy(config = block(it.config)) }
            configSaved = true
            next
        }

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
