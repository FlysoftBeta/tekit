package app.tekit.primary

import android.util.Log
import app.tekit.protocol.describe
import app.tekit.state.AppConfig
import app.tekit.state.AppState
import app.tekit.state.AppStateStore
import app.tekit.state.InstallerAppConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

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
    private var installerConfigApplied = false
    private val initialLoad = CompletableDeferred<Unit>()

    /** Whether the initial record has been loaded and published. */
    @Volatile
    var loaded = false
        private set

    val state: AppState get() = readPublished()

    fun start(afterLoad: (Boolean) -> Unit) {
        synchronized(startupLock) {
            if (started) return
            stateExistedAtStart = store.exists()
            started = true
        }
        scope.launch {
            try {
                val initial = loadOrReportError()
                if (initial != null) {
                    synchronized(stateLock) {
                        publish(initial, true)
                        loaded = true
                    }
                }
            } finally {
                initialLoad.complete(Unit)
            }
            afterLoad(loaded)
        }
    }

    private fun loadOrReportError(): AppState? =
        try {
            CompanionSetupTrigger.loadOrSeedFreshInstall(store)
        } catch (failure: RuntimeException) {
            reportError("读取或初始化 app-state.json 失败：${failure.describe()}")
            null
        }

    suspend fun awaitLoad() {
        initialLoad.await()
    }

    /** Claims one valid installer config after the fresh record has been published. */
    fun takeInstallerConfig(encoded: String): AppConfig? {
        if (synchronized(startupLock) { stateExistedAtStart }) {
            Log.i(TAG, "ignoring installer appConfig: existing state")
            return null
        }
        val config =
            try {
                InstallerAppConfig.decode(encoded)
            } catch (failure: IllegalArgumentException) {
                Log.e(TAG, "invalid installer appConfig: ${failure.describe()}", failure)
                return null
            }
        runBlocking { awaitLoad() }
        if (!loaded) return null
        synchronized(startupLock) {
            if (!InstallerAppConfig.shouldApply(stateExistedAtStart, installerConfigApplied)) {
                Log.i(TAG, "installer appConfig already applied")
                return null
            }
            installerConfigApplied = true
        }
        Log.i(TAG, "applying the installer appConfig")
        return config
    }

    /** Serializes setup scheduling with intent updates. The action cannot suspend. */
    fun <T> withStateLock(action: () -> T): T = synchronized(stateLock, action)

    /** Persists and publishes under the same lock so a concurrent writer sees the latest record. */
    fun persist(block: (AppState) -> AppState): AppState =
        synchronized(stateLock) {
            check(loaded) { "产品记录未就绪" }
            val next = store.update(requireValid = true, block = block)
            publish(next, false)
            next
        }

    private companion object {
        const val TAG = "PrimaryState"
    }
}
