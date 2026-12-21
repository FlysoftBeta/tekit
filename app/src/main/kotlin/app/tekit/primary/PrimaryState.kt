package app.tekit.primary

import android.util.Log
import app.tekit.protocol.describe
import app.tekit.state.AppConfig
import app.tekit.state.AppState
import app.tekit.state.AppStateStore
import app.tekit.state.CompanionSetupIntent
import app.tekit.state.InstallerAppConfig
import app.tekit.state.InvalidAppStateRecord
import app.tekit.state.SharedPrimaryPreferences
import app.tekit.state.toSharedPrimaryPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext

/** Owns loading, installer configuration and writes to the product record. */
internal class PrimaryState(
    private val store: AppStateStore,
    private val scope: CoroutineScope,
    private val readPublished: () -> AppState,
    private val publish: (AppState, Boolean) -> Unit,
    private val clearLoadError: (String) -> Unit = {},
    private val log: (priority: Int, message: String) -> Unit = { _, _ -> },
    private val reportError: (String) -> Unit,
) {
    private data class LoadFailure(val message: String, val retryable: Boolean)

    private val stateLock = Any()
    private val startupLock = Any()
    // Installed before loading and visible to writers through the loaded publication.
    private var onConfigured: (() -> Unit)? = null
    private var loadAttempt = CompletableDeferred<LoadFailure?>()

    /** Whether the initial record has been loaded and published. */
    @Volatile
    var loaded = false
        private set

    val state: AppState get() = readPublished()
    val loadedState: AppState? get() = if (loaded) state else null
    val sharedPrimaryPreferences: SharedPrimaryPreferences? get() = loadedState?.toSharedPrimaryPreferences()

    /** Starts loading and runs [onConfigured] after the first settled record is published. */
    fun start(onConfigured: () -> Unit) {
        synchronized(startupLock) {
            if (this.onConfigured != null) return
            this.onConfigured = onConfigured
            launchLoad(loadAttempt)
        }
    }

    private fun launchLoad(
        attempt: CompletableDeferred<LoadFailure?>,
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
            if (!initial.installerConfigPending) checkNotNull(onConfigured).invoke()
        }
        job.invokeOnCompletion { cause ->
            if (cause != null) attempt.completeExceptionally(cause)
        }
    }

    /** Waits for the current load attempt and returns its error, if any. */
    suspend fun awaitLoad(): String? = synchronized(startupLock) { loadAttempt }.await()?.message

    /** Settings can retry a transient load failure that was already complete when it arrived. */
    private suspend fun awaitSettingsLoad(): String? {
        val (attempt, wasCompleted) = synchronized(startupLock) { loadAttempt to loadAttempt.isCompleted }
        val failure = attempt.await() ?: return null
        if (!wasCompleted || !failure.retryable) return failure.message
        coroutineContext.ensureActive()
        return synchronized(startupLock) {
            if (loadAttempt === attempt) {
                loadAttempt = CompletableDeferred()
                launchLoad(loadAttempt, previousError = failure.message)
            }
            loadAttempt
        }.await()?.message
    }

    /** On the caller's I/O context, prepares a settled record for Settings or returns its error. */
    suspend fun prepareSettings(encoded: String?, installCompanion: Boolean): String? {
        awaitSettingsLoad()?.let { return it }
        val context = coroutineContext
        val applied = try {
            synchronized(stateLock) {
                if (!state.installerConfigPending) return null
                val config = decodeInstallerConfig(encoded)
                context.ensureActive()
                persist { current ->
                    current.copy(
                        config = config ?: current.config,
                        companionSetupIntent = if (installCompanion) {
                            current.companionSetupIntent
                        } else {
                            CompanionSetupIntent.MANUAL_ONLY
                        },
                        installerConfigPending = false,
                    )
                }
                config != null
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: RuntimeException) {
            val message = "保存安装配置失败：${failure.describe()}"
            reportError(message)
            return message
        }
        if (applied) log(Log.INFO, "applied the installer appConfig")
        return null
    }

    private fun decodeInstallerConfig(encoded: String?): AppConfig? {
        if (encoded.isNullOrEmpty()) return null
        return try {
            InstallerAppConfig.decode(encoded)
        } catch (_: IllegalArgumentException) {
            log(Log.ERROR, "invalid installer appConfig")
            null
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
            val wasPending = state.installerConfigPending
            val next = store.update(block)
            publish(next, false)
            if (wasPending && !next.installerConfigPending) {
                scope.launch { checkNotNull(onConfigured).invoke() }
            }
            next
        }
}

internal data class PrimaryStateChanges(
    val devicePolicy: Boolean = false,
    val logCollection: Boolean = false,
)

internal fun primaryStateChanges(previous: AppState, next: AppState, initial: Boolean): PrimaryStateChanges {
    if (initial || previous.installerConfigPending || next.installerConfigPending) return PrimaryStateChanges()
    return PrimaryStateChanges(
        devicePolicy = previous.toDevicePolicy() != next.toDevicePolicy(),
        logCollection = previous.config.logCollect != next.config.logCollect,
    )
}
