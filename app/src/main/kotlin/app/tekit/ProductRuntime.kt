package app.tekit

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Environment
import android.os.UserManager
import android.util.Log
import androidx.core.content.ContextCompat
import app.tekit.primary.PrimaryVpnStartup
import app.tekit.DaemonRegistry.Attachment
import app.tekit.logs.LogBuffer
import app.tekit.logs.LogCollector
import app.tekit.logs.LogDocument
import app.tekit.logs.LogEvent
import app.tekit.logs.LogFilter
import app.tekit.logs.LogLines
import app.tekit.logs.LogSession
import app.tekit.logs.LogView
import app.tekit.logs.LogViewBuilder
import app.tekit.protocol.AppListChangeKey
import app.tekit.protocol.AppListPlan
import app.tekit.protocol.AppListSyncResult
import app.tekit.protocol.CompanionRemoveResult
import app.tekit.protocol.CompanionSetupResult
import app.tekit.protocol.DaemonStatus
import app.tekit.protocol.DisplayBaselineParams
import app.tekit.protocol.DisplayDensityParams
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.ManagedProfileDeleteResult
import app.tekit.protocol.MdmInstalled
import app.tekit.protocol.Method
import app.tekit.protocol.Methods
import app.tekit.protocol.PermissionSnapshot
import app.tekit.protocol.RpcException
import app.tekit.protocol.StartActivityParams
import app.tekit.protocol.UpdatePhase
import app.tekit.protocol.UpdateStatus
import app.tekit.protocol.describe
import app.tekit.state.AppConfig
import app.tekit.state.AppState
import app.tekit.state.AppStateStore
import app.tekit.state.CompanionSetupIntent
import app.tekit.state.InstallerAppConfig
import app.tekit.vpn.CrossProfileVpnSession
import app.tekit.vpn.KernelReloadState
import app.tekit.vpn.VpnConfig
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnState
import app.tekit.vpn.VpnStateSource
import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArraySet
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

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

/**
 * Owns the Primary product record and publishes it together with the current daemon readiness.
 */
class ProductRuntime internal constructor(
    private val store: AppStateStore,
    private val appContext: Context,
    private val logBufferFile: File,
) {
    data class Snapshot(
        val state: AppState,
        val daemonGeneration: Long?,
        val daemonAttached: Boolean,
        val daemonStatus: DaemonStatus?,
        val permissions: PermissionSnapshot?,
        val statusText: String,
        val lastError: String?,
        val lastInstallMessage: String? = null,
        val lastUpdateMessage: String? = null,
        val lastCompanionRemoveMessage: String? = null,
        val lastManagedProfileDeleteMessage: String? = null,
        val lastAppListMessage: String? = null,
    ) {
        val daemonReady: Boolean get() = daemonGeneration != null
    }

    /** The live capture state shown by the log screen. */
    data class LogsState(
        /** Changes with the stored lines and events; zero until the log buffer is open. */
        val revision: Long = 0,
        val collecting: Boolean = false,
        val lastError: String? = null,
    )

    /** The open log buffer with everything that reads or writes it. */
    private class Logs(
        val buffer: LogBuffer,
        val session: LogSession,
        val collector: LogCollector,
    ) {
        val lines = LogLines(buffer)
        val viewBuilder = LogViewBuilder(buffer)
        val viewLock = Mutex()
    }

    fun interface Listener {
        fun onRuntimeChanged(snapshot: Snapshot)
    }

    private val appListSync = AppListSync()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutableVpnConfig = MutableStateFlow<VpnConfig?>(null)
    private val mutableLogs = MutableStateFlow(LogsState())
    private val listeners = CopyOnWriteArraySet<Listener>()
    private val daemonSession = PrimaryDaemonSession(
        scope = scope,
        readPolicy = { if (stateLoaded) snapshot.state.config.toDevicePolicy() else null },
        onReady = ::requestCompanionSetup,
    )
    internal val daemonClient: DaemonClient get() = daemonSession.client

    internal fun readyDaemonClient(): DaemonClient = daemonSession.clientFor(requireDaemon())
    private var updateSettleJob: Job? = null
    private var started = false

    private val companionSetupLock = Any()
    private var companionSetupRequested = false
    private var companionSetupJob: Job? = null

    /**
     * Whether the Primary found `app-state.json` when [start] began. It gates only the installer
     * appConfig: a missing record is a fresh install whose appConfig applies, while an existing
     * record is the user's state. The setup trigger reads the recorded intent.
     */
    @Volatile
    private var stateExistedAtStart = false

    /** Completed once [start] published the initial state; [applyInstallerConfig] waits for it. */
    private val initialStateLoaded = CompletableDeferred<Unit>()

    /** Arbitrates the once-per-process application of the installer appConfig. */
    private val installerConfigLock = Any()

    @Volatile
    private var installerConfigApplied = false

    @Volatile
    private var stateLoaded = false

    private val profileVpnLock = Mutex()

    /** Guards every read-modify-write of [snapshot] and the publication that follows it. */
    private val publishLock = Any()

    /** Serializes state changes and their publication. */
    private val stateLock = Any()

    private val logsLock = Any()
    private var logsPreparing = false

    private var unlockReceiver: BroadcastReceiver? = null

    @Volatile
    private var openLogs: Logs? = null

    /** Conflated wake-ups for the log page: a noisy capture must not rebuild it per line. */
    private val logsRefresh = Channel<Unit>(Channel.CONFLATED)

    init {
        scope.launch {
            for (ignored in logsRefresh) {
                publishLogs()
                delay(LOGS_REFRESH_INTERVAL_MS)
            }
        }
    }

    @Volatile
    var snapshot: Snapshot = Snapshot(
        state = AppState(),
        daemonGeneration = null,
        daemonAttached = false,
        daemonStatus = null,
        permissions = null,
        statusText = STATUS_DISCONNECTED,
        lastError = null,
    )
        private set

    private val mutableSnapshot = MutableStateFlow(snapshot)

    /** The published [Snapshot] as a flow; Compose collects this and the listener API stays as is. */
    val snapshotFlow: StateFlow<Snapshot> = mutableSnapshot.asStateFlow()

    /** The capture state; the log screen collects this. */
    val logs: StateFlow<LogsState> = mutableLogs.asStateFlow()

    /** True after [start] published the initial state and the VPN config. */
    val configLoaded: Boolean get() = stateLoaded

    val state: AppState get() = snapshot.state
    val currentState: AppState get() = snapshot.state
    val daemonReady: Boolean get() = daemonSession.readyAttachment() != null
    val daemonAttached: Boolean get() = daemonSession.attached
    val lastError: String? get() = snapshot.lastError
    val lastInstallMessage: String? get() = snapshot.lastInstallMessage
    val lastUpdateMessage: String? get() = snapshot.lastUpdateMessage
    val lastCompanionRemoveMessage: String? get() = snapshot.lastCompanionRemoveMessage
    val lastManagedProfileDeleteMessage: String? get() = snapshot.lastManagedProfileDeleteMessage
    val lastAppListMessage: String? get() = snapshot.lastAppListMessage

    /** The VPN snapshot most recently published to [VpnStateSource]. */
    val vpnConfig: StateFlow<VpnConfig?> = mutableVpnConfig.asStateFlow()

    /** The VPN service's state; the service owns it and the App only observes it. */
    val vpnState: StateFlow<VpnState> get() = VpnController.state
    val kernelReload: StateFlow<KernelReloadState> get() = VpnController.kernelReload

    /** Loads the initial snapshot and arms the daemon, update and log tracks. */
    fun start() {
        if (started) return
        started = true
        // Captured before the first load or write: a missing record is a fresh install, whatever
        // the loaded defaults look like.
        stateExistedAtStart = store.exists()
        scope.launch {
            val loaded = try {
                CompanionSetupTrigger.loadOrSeedFreshInstall(store)
            } catch (failure: RuntimeException) {
                reportError("读取或初始化 app-state.json 失败：${failure.describe()}")
                null
            }
            try {
                if (loaded != null) {
                    synchronized(stateLock) {
                        stateLoaded = true
                        publish { it.copy(state = loaded) }
                    }
                    CrossProfileVpnSession.setVpnWanted(loaded.vpnWanted)
                }
            } finally {
                initialStateLoaded.complete(Unit)
            }
            if (loaded != null) {
                observeVpnStops()
                recoverUpdate()
            }
            observeDaemonSession()
            daemonSession.start()
            waitForLogStorage()
        }
    }

    /**
     * Applies the installer's opaque appConfig to a fresh install.
     *
     * [SettingsActivity] calls this before the first frame. The payload is decoded strictly and
     * applied at most once per process; the Primary applies it only when it found no
     * `app-state.json` at start, so it never overwrites existing user state. The fresh record has
     * already been seeded with [CompanionSetupIntent.PENDING] at start, and this config write
     * preserves that intent. A malformed payload is logged and ignored, so the installer itself
     * never fails. The write to `app-state.json` waits for the initial state publication.
     */
    fun applyInstallerConfig(encoded: String) {
        if (encoded.isEmpty()) return
        start()
        if (stateExistedAtStart) {
            Log.i(TAG, "ignoring installer appConfig: existing state")
            return
        }
        val config =
            try {
                InstallerAppConfig.decode(encoded)
            } catch (failure: IllegalArgumentException) {
                Log.e(TAG, "invalid installer appConfig: ${failure.describe()}", failure)
                return
            }
        // The initial load publishes asynchronously; waiting for it keeps that older snapshot from
        // overwriting the applied config.
        runBlocking { initialStateLoaded.await() }
        if (!stateLoaded) return
        synchronized(installerConfigLock) {
            if (!InstallerAppConfig.shouldApply(stateExistedAtStart, installerConfigApplied)) {
                Log.i(TAG, "installer appConfig already applied")
                return
            }
            installerConfigApplied = true
        }
        Log.i(TAG, "applying the installer appConfig")
        updateState { state -> state.copy(config = config) }
        scope.launch { applyLogConfig() }
    }

    fun addListener(listener: Listener) {
        listeners.add(listener)
        val current = synchronized(publishLock) { snapshot }
        listener.onRuntimeChanged(current)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    /**
     * Persists a state change, publishes it and pushes the derived policy to a live daemon.
     */
    fun updateState(block: (AppState) -> AppState) {
        try {
            persistState(block)
        } catch (failure: RuntimeException) {
            reportError("保存状态失败：${failure.describe()}")
            return
        }
        scope.launch { pushCurrentPolicy() }
    }

    /**
     * Applies a state change and publishes it, throwing when the Primary's store write fails.
     *
     * A caller that must not continue without the record (a self update) uses this instead of
     * [updateState], which only reports the failure. Performs blocking I/O.
     */
    internal fun persistState(block: (AppState) -> AppState): AppState =
        synchronized(stateLock) {
            check(stateLoaded) { "产品记录未就绪" }
            val next = store.update(requireValid = true, block = block)
            publish { it.copy(state = next) }
            next
        }

    /** Persists the config and reconciles device policy when the Primary session is ready. */
    suspend fun updateConfig(block: (AppConfig) -> AppConfig): AppState {
        val next = try {
            persistState { state -> state.copy(config = block(state.config)) }
        } catch (failure: RuntimeException) {
            val message = "保存配置失败：${failure.describe()}"
            reportError(message)
            throw IllegalStateException(message, failure)
        }
        scope.launch {
            pushCurrentPolicy()
            applyLogConfig()
        }.join()
        return next
    }

    /** Runs one business RPC through the ready Primary session. */
    suspend fun <P, R> daemonCall(method: Method<P, R>, params: P): R {
        try {
            return daemonClient.call(method, params)
        } catch (failure: RpcException) {
            if (failure.code == ErrorCode.UNAVAILABLE) {
                throw RpcException(failure.code, NEEDS_DAEMON, failure)
            }
            throw failure
        }
    }

    /** Requests a deliberate daemon stop on the current Primary session. */
    suspend fun stopDaemon() {
        val attachment = requireDaemon()
        try {
            daemonSession.clientFor(attachment).call(Methods.SystemStop, Unit)
            daemonSession.markStopping(attachment)
        } catch (failure: RpcException) {
            reportError("停止 daemon 失败：${failure.describe()}")
            throw failure
        }
    }

    /**
     * Reads the panel baseline density through `display.baseline(measure = true)`.
     *
     * Returns null when the daemon is missing, predates the method or reports an invalid density;
     * the reason is published as [Snapshot.lastError], with [NEEDS_DAEMON] for the unavailable
     * cases.
     */
    internal suspend fun displayBaseline(daemon: DaemonClient): Int? {
        val density = try {
            daemon.call(Methods.DisplayBaseline, DisplayBaselineParams(measure = true)).density
        } catch (failure: RpcException) {
            reportError("读取显示基准失败：${failure.describe()}")
            return null
        }
        if (density <= 0) {
            reportError("daemon 返回的显示基准无效：$density")
            return null
        }
        return density
    }

    /** Applies a temporary density and returns the density the daemon will restore. */
    internal suspend fun displayTry(density: Int, daemon: DaemonClient): Int {
        val trial = try {
            daemon.call(Methods.DisplayTry, DisplayDensityParams(density))
        } catch (failure: RpcException) {
            reportError("调整显示密度失败：${failure.describe()}")
            throw failure
        }
        return trial.previousDensity
    }

    /** Keeps the density of the open trial. */
    internal suspend fun displayConfirm(daemon: DaemonClient) {
        try {
            daemon.call(Methods.DisplayConfirm, Unit)
        } catch (failure: RpcException) {
            reportError("确认显示密度失败：${failure.describe()}")
            throw failure
        }
    }

    /** Restores the density from before the open trial. */
    internal suspend fun displayCancel(daemon: DaemonClient) {
        try {
            daemon.call(Methods.DisplayCancel, Unit)
        } catch (failure: RpcException) {
            reportError("取消显示密度调整失败：${failure.describe()}")
            throw failure
        }
    }

    /**
     * Persists an opened trial before the daemon is asked to apply it. Blocking I/O.
     *
     * The record is written first so a daemon call whose reply is lost, or a process death right
     * after the call, still leaves the trial record in the state file.
     */
    suspend fun beginDisplayTrial(baseDensity: Int, targetDensity: Int, startedAt: Long) {
        persistState { state ->
            state.copy(
                display = state.display.trialStarted(baseDensity, targetDensity, startedAt),
            )
        }
    }

    /** Persists the confirmed density. Blocking I/O. */
    suspend fun confirmDisplayTrial(targetDensity: Int) {
        persistState { state ->
            state.copy(display = state.display.trialConfirmed(targetDensity))
        }
    }

    /** Persists a cleared trial record. Blocking I/O. */
    suspend fun clearDisplayTrial() {
        persistState { state -> state.copy(display = state.display.trialCleared()) }
    }

    /**
     * Cancels an open density trial from a lifecycle callback without blocking it.
     *
     * The persisted record is cleared only after `display.cancel` succeeds. A missing daemon or a
     * failed call keeps the record. Nothing is reported to the user: the Activity that owned the
     * trial no longer exists.
     */
    internal fun cancelDisplayTrial(daemon: DaemonClient) {
        scope.launch {
            try {
                daemon.call(Methods.DisplayCancel, Unit)
            } catch (failure: RpcException) {
                Log.w(TAG, "could not cancel the display trial: ${failure.describe()}")
                return@launch
            }
            if (!daemon.isAvailable()) return@launch
            try {
                persistState { state -> state.copy(display = state.display.trialCleared()) }
            } catch (failure: RuntimeException) {
                Log.w(
                    TAG,
                    "could not persist the cancelled display trial: ${failure.describe()}",
                )
            }
        }
    }

    /** Runs a handshake or refreshes a ready daemon session. */
    fun refresh() {
        daemonSession.retry()
    }

    fun startVpn() = setVpnWanted(true)

    fun disableVpn() = setVpnWanted(false)

    private fun setVpnWanted(wanted: Boolean) {
        scope.launch {
            initialStateLoaded.await()
            profileVpnLock.withLock {
                if (!stateLoaded || (snapshot.state.vpnWanted != wanted && !persistVpnWantedNow(wanted))) return@withLock
                CrossProfileVpnSession.setVpnWanted(wanted)
            }
            PrimaryVpnStartup.onVpnIntentChanged()
        }
    }

    /** Serializes local policy reconciliation with changes to the saved intent. */
    internal suspend fun withVpnIntent(action: (Boolean) -> Unit) {
        profileVpnLock.withLock {
            if (configLoaded) action(snapshot.state.vpnWanted)
        }
    }

    fun reloadVpn() {
        VpnController.reload(appContext)
    }

    private fun publishLogs() {
        val logs = openLogs ?: return
        mutableLogs.update {
            it.copy(revision = it.revision + 1, collecting = logs.collector.isCollecting)
        }
    }

    /** Records an event now; throws while capture is not running. */
    fun captureLogNow() {
        requireLogs().collector.captureNow()
        mutableLogs.update { it.copy(lastError = null) }
    }

    /** Drops every stored line and event. */
    fun clearLogs() {
        requireLogs().session.clear()
        publishLogs()
    }

    /** The stored lines under [filter] with the events on them, built on the IO dispatcher. */
    suspend fun logView(filter: LogFilter): LogView =
        withContext(Dispatchers.IO) {
            val logs = requireLogs()
            logs.viewLock.withLock {
                logs.viewBuilder.build(filter, logs.session.events()) { ensureActive() }
            }
        }

    /** Reads the text of the rows of a [LogView]. */
    val logLines: LogLines get() = requireLogs().lines

    /** The text of one event under the saved filter; null when none of its lines are left. */
    internal fun logDocument(eventId: Long): LogDocument? {
        val logs = openLogs ?: return null
        val event: LogEvent = logs.session.events().firstOrNull { it.id == eventId } ?: return null
        val view = LogViewBuilder(logs.buffer).build(state.logFilter, listOf(event), only = event)
        val range = view.events.firstOrNull() ?: return null
        return LogDocument(view, view.rowsBetween(range.start, range.end), LogLines(logs.buffer))
    }

    /** Remembers the filter of the log page. */
    fun setLogFilter(filter: LogFilter) {
        persistState { it.copy(logFilter = filter) }
    }

    private fun applyLogConfig() {
        synchronized(logsLock) {
            openLogs?.collector?.start(snapshot.state.config.logCollect)
        }
    }

    private fun requireLogs(): Logs = openLogs ?: throw IllegalStateException("日志缓冲尚未就绪")

    /**
     * Shared storage is mounted only after the first unlock. The process is direct-boot aware, so
     * wait for the unlock broadcast before touching [logBufferFile].
     */
    private fun waitForLogStorage() {
        val userManager = appContext.getSystemService(UserManager::class.java)
        if (userManager == null || userManager.isUserUnlocked) {
            onLogStorageUnlocked()
            return
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != Intent.ACTION_USER_UNLOCKED) return
                unregisterUnlockReceiver()
                onLogStorageUnlocked()
            }
        }
        unlockReceiver = receiver
        try {
            ContextCompat.registerReceiver(
                appContext,
                receiver,
                IntentFilter(Intent.ACTION_USER_UNLOCKED),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        } catch (failure: RuntimeException) {
            Log.e(TAG, "could not wait for the unlock broadcast: ${failure.describe()}")
            return
        }
        // The broadcast may have arrived between the check and the registration.
        if (userManager.isUserUnlocked) {
            unregisterUnlockReceiver()
            onLogStorageUnlocked()
        }
    }

    private fun unregisterUnlockReceiver() {
        val receiver = unlockReceiver ?: return
        unlockReceiver = null
        try {
            appContext.unregisterReceiver(receiver)
        } catch (failure: IllegalArgumentException) {
            Log.w(TAG, "the unlock receiver was not registered: ${failure.describe()}")
        }
    }

    /** Starts the log storage preparation once; its I/O runs on [Dispatchers.IO]. */
    private fun onLogStorageUnlocked() {
        synchronized(logsLock) {
            if (openLogs != null || logsPreparing) return
            logsPreparing = true
        }
        scope.launch(Dispatchers.IO) { prepareLogStorage() }
    }

    /** Opens the log buffer off the main thread once shared storage is mounted, then starts capture. */
    private suspend fun prepareLogStorage() {
        val mounted = withTimeoutOrNull(STORAGE_MOUNT_TIMEOUT_MS) {
            while (Environment.getExternalStorageState() != Environment.MEDIA_MOUNTED) {
                delay(STORAGE_MOUNT_POLL_MS)
            }
        }
        if (mounted == null) Log.w(TAG, "shared storage is not mounted; logs cannot be saved")
        val config = snapshot.state.config.logCollect
        val buffer = try {
            LogBuffer.open(logBufferFile, config.bufferMegabytes * BYTES_PER_MEGABYTE)
        } catch (failure: IOException) {
            Log.w(TAG, "could not open the log buffer: ${failure.describe()}")
            mutableLogs.update { it.copy(lastError = "打开日志缓冲失败：${failure.describe()}") }
            synchronized(logsLock) { logsPreparing = false }
            return
        }
        val session = LogSession(buffer)
        val collector = LogCollector(
            session = session,
            readyAttachment = daemonSession::readyAttachment,
            clientFor = daemonSession::clientFor,
            scope = scope,
            listener = object : LogCollector.Listener {
                override fun onCollectorChanged() {
                    logsRefresh.trySend(Unit)
                }

                override fun onCollectorError(message: String) {
                    mutableLogs.update { it.copy(lastError = message) }
                }
            },
        )
        synchronized(logsLock) {
            openLogs = Logs(buffer, session, collector)
            logsPreparing = false
        }
        applyLogConfig()
    }

    /**
     * Republishes the snapshot for the current state. [PendingInstalls] changes between state
     * writes during an install, so the install path calls this after updating that set.
     */
    internal fun refreshVpnConfig() {
        synchronized(publishLock) {
            if (stateLoaded) publishVpnConfig(snapshot.state)
        }
    }

    /** Runs `system.repair`; returns false without starting when no daemon session exists. */
    fun repairPermissions(): Boolean {
        val attachment = daemonSession.readyAttachment() ?: run {
            reportError("daemon 未就绪，无法修复权限")
            return false
        }
        scope.launch {
            try {
                val repaired = daemonSession.clientFor(attachment).call(Methods.SystemRepair, Unit)
                daemonSession.updatePermissions(attachment, repaired)
                publish {
                    if (daemonSession.readyAttachment() === attachment) it.copy(lastError = null) else it
                }
            } catch (failure: RpcException) {
                reportError("修复权限失败：${failure.describe()}", attachment)
            }
        }
        return true
    }

    /**
     * Opens [component] through the daemon, which starts it as uid 1000 with `am start -W`. A
     * process without an ActivityManager ProcessRecord cannot start an activity itself.
     *
     * A missing daemon or a daemon without `system.startActivity` becomes [NEEDS_DAEMON].
     */
    suspend fun startOemActivity(component: String) {
        daemonCall(Methods.SystemStartActivity, StartActivityParams(component))
    }

    /**
     * Fetches the OEM application list, uploads its gzip payload for `mdm.appListPlan` and returns
     * the changes it would make. Nothing is written; the outcome is published as
     * [Snapshot.lastAppListMessage] and a failure is rethrown for the UI.
     */
    suspend fun appListPlan(): AppListPlan =
        try {
            val plan = appListSync.plan(this)
            publish {
                it.copy(
                    lastError = null,
                    lastAppListMessage = "应用列表：${plan.synced} 条，待变更 ${plan.entries.size} 项",
                )
            }
            plan
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: RpcException) {
            failAppList("读取应用列表失败", failure)
            throw failure
        } catch (failure: Exception) {
            val error = RpcException(ErrorCode.INTERNAL, failure.describe(), failure)
            failAppList("读取应用列表失败", error)
            throw error
        }

    /**
     * Applies the selected changes of [plan] with `mdm.appListApply`; the list is uploaded again
     * with the keep set of the current state. The result is published as
     * [Snapshot.lastAppListMessage] and a failure is rethrown for the UI.
     */
    suspend fun appListApply(
        plan: AppListPlan,
        selected: List<AppListChangeKey>,
    ): AppListSyncResult =
        try {
            val result = appListSync.apply(this, plan, selected)
            publish {
                it.copy(
                    lastError = null,
                    lastAppListMessage =
                        "应用列表已更新：新增 ${result.inserted}、更新 ${result.updated}、" +
                            "删除 ${result.deleted}，目录共 ${result.rows} 行",
                )
            }
            result
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: RpcException) {
            failAppList("更新系统应用失败", failure)
            throw failure
        } catch (failure: Exception) {
            val error = RpcException(ErrorCode.INTERNAL, failure.describe(), failure)
            failAppList("更新系统应用失败", error)
            throw error
        }

    /**
     * Replaces the persisted application-list blocklist.
     *
     * The packages are trimmed, blank entries are dropped, duplicates removed and the result sorted,
     * so the stored list is stable. Blocking I/O: the caller runs this off the main thread.
     */
    suspend fun updateAppListBlocklist(packages: Set<String>) {
        val normalized = packages
            .map(String::trim)
            .filter(String::isNotEmpty)
            .distinct()
            .sorted()
        persistState { state -> state.copy(appListBlocklist = normalized) }
    }

    internal suspend fun registerOutsidePackage(prepared: PreparedInstall, acceptUnknownVersion: Boolean) {
        ManagedApps.register(this, prepared, acceptUnknownVersion, readyDaemonClient())
    }

    internal suspend fun deleteOutsideRegistration(packageName: String) {
        ManagedApps.deleteRegistration(this, packageName, readyDaemonClient())
    }

    internal suspend fun installOutsidePackage(
        prepared: PreparedInstall,
        selected: Set<String>,
    ): MdmInstalled {
        val daemon = readyDaemonClient()
        setInstallMessage("正在域外安装 ${prepared.base.label}…")
        return try {
            val installed = ManagedApps.install(this, prepared, selected, daemon)
            setInstallMessage("已在域外安装 ${prepared.base.label}（${installed.packageName}）")
            installed
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            val prefix = if (failure is RpcException && failure.code.mayHaveExecuted) {
                "域外安装结果待确认"
            } else {
                "域外安装未完成"
            }
            setInstallMessage("$prefix：${failure.describe()}")
            throw failure
        }
    }

    internal suspend fun uninstallOutsidePackage(packageName: String) {
        ManagedApps.uninstall(this, packageName, readyDaemonClient())
    }

    /**
     * Replaces the main Companion and the managed App with the APK in [file] through
     * `update.install`. The caller waits; the result is published as
     * [Snapshot.lastUpdateMessage] and a failure is rethrown for the UI.
     *
     * [file] is the composite update package or its first volume. [nextVolume] is asked for each
     * following volume the zstd stream needs and returns the file the user picked. The persisted
     * `update` record is written by [SelfUpdate] before the daemon call, so a process death caused
     * by replacing the managed App is recovered on the next start.
     */
    suspend fun updateSelf(
        file: File,
        nextVolume: suspend (number: Int) -> File,
    ): UpdateStatus {
        val daemon = readyDaemonClient()
        setUpdateMessage("正在安装主侧与当前 App 的更新…")
        return try {
            val status = SelfUpdate.installPackage(appContext, this, file, nextVolume, daemon)
            setUpdateMessage(updateStatusMessage(status))
            status
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: RpcException) {
            // An executed request keeps INSTALLING; the message must not claim it definitely failed.
            val prefix = if (failure.code.mayHaveExecuted) "更新结果未知" else "更新失败"
            setUpdateMessage("$prefix：${failure.describe()}")
            if (failure.code.mayHaveExecuted) {
                recoverUpdate()
            }
            throw failure
        } catch (failure: Exception) {
            setUpdateMessage("更新失败：${failure.describe()}")
            throw failure
        }
    }

    /** Saves manual-only setup and asks the daemon to remove and confirm the Main User Companion. */
    suspend fun removeCompanion(): CompanionRemoveResult {
        setCompanionRemoveMessage("正在移除主侧 Companion…")
        return try {
            val rpc = readyDaemonClient()
            val result = CompanionRemoval.afterDisablingAutomaticSetup(
                disableAutomaticSetup = { persistState(CompanionRemoval::manualSetupOnly) },
                call = {
                    if (synchronized(companionSetupLock) { companionSetupJob?.isActive == true }) {
                        throw RpcException(
                            ErrorCode.UNAVAILABLE,
                            "主侧 Companion 正在设置，请在设置结束后重试移除",
                        )
                    }
                    rpc.call(Methods.CompanionRemove, Unit, COMPANION_REMOVE_TIMEOUT_MS)
                },
            )
            setCompanionRemoveMessage(companionRemoveMessage(result))
            result
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            val message = if (failure.isMaintenanceOutcomeUnknown()) {
                "无法确认主侧 Companion 的移除结果。请检查主用户的应用状态，再按需重试"
            } else {
                "移除主侧 Companion 失败"
            }
            setCompanionRemoveMessage("$message：${failure.describe()}")
            throw failure
        }
    }

    /** Persists the setup intent and drives it through a successful Primary handshake. */
    suspend fun retryCompanionSetup(): Boolean {
        if (!daemonAttached) {
            reportError("daemon 未连接，无法重试主侧 Companion 设置")
            return false
        }
        synchronized(stateLock) {
            synchronized(companionSetupLock) {
                if (companionSetupJob?.isActive == true) {
                    reportError("主侧 Companion 设置正在进行")
                    return false
                }
                try {
                    persistState { CompanionSetupTrigger.retry(it) }
                } catch (failure: RuntimeException) {
                    reportError("保存状态失败：${failure.describe()}")
                    return false
                }
                companionSetupRequested = false
            }
        }
        val attempt = daemonSession.retry()
        attempt?.join()
        fun setupRequested() = synchronized(companionSetupLock) { companionSetupRequested }
        // A retry can join an attempt that already checked the setup intent.
        if (attempt != null && daemonReady && CompanionSetupTrigger.retryNeedsHandshake(setupRequested())) {
            daemonSession.retry()?.join()
        }
        return setupRequested()
    }

    /**
     * Asks the daemon to delete its managed profile. Android can stop the Primary during deletion.
     * Progress and any received result are published as [Snapshot.lastManagedProfileDeleteMessage].
     */
    suspend fun deleteManagedProfile(): ManagedProfileDeleteResult {
        setManagedProfileDeleteMessage("正在删除 managed profile…")
        return try {
            val result = daemonClient.call(Methods.ManagedProfileDelete, Unit)
            setManagedProfileDeleteMessage(managedProfileDeleteMessage(result))
            result
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            val message = if (failure.isMaintenanceOutcomeUnknown()) {
                "无法确认 managed profile 的删除结果。请在 Android 设置中检查资料状态，再按需重试"
            } else {
                "删除 managed profile 失败"
            }
            setManagedProfileDeleteMessage("$message：${failure.describe()}")
            throw failure
        }
    }

    /**
     * Settles an update record left open by a previous process.
     *
     * Only the installed managed App version proves a completed installation update; an
     * `INSTALLING` record stays open for [UpdateRecovery.SETTLE_GRACE_MS], which covers the
     * daemon's install budget for the main Companion and the managed App. The check runs after
     * the state load, on daemon attach and once the grace deadline passes.
     */
    private fun recoverUpdate() {
        val settled =
            try {
                UpdateRecovery.settle(
                    current = snapshot.state.update,
                    installedVersionCode = SelfUpdate.installedVersionCode(appContext),
                    now = System.currentTimeMillis(),
                )
            } catch (failure: RuntimeException) {
                reportError("读取更新状态失败：${failure.describe()}")
                return
            }
        if (settled == null) {
            scheduleUpdateSettle()
            return
        }
        val persisted =
            try {
                persistState { state -> state.copy(update = settled) }
            } catch (failure: RuntimeException) {
                reportError("保存更新状态失败：${failure.describe()}")
                return
            }
        when (persisted.update.phase) {
            UpdatePhase.COMPLETE ->
                setUpdateMessage(
                    "主侧与当前 App 更新已完成（版本 ${persisted.update.targetVersionCode}）",
                )
            UpdatePhase.FAILED ->
                setUpdateMessage("更新失败：${persisted.update.detail ?: "更新未生效"}")
            else -> scheduleUpdateSettle()
        }
    }

    /** Wakes [recoverUpdate] when an open install's grace deadline passes. */
    private fun scheduleUpdateSettle() {
        val update = snapshot.state.update
        if (update.phase != UpdatePhase.INSTALLING || update.startedAt <= 0) return
        val remaining = update.startedAt + UpdateRecovery.SETTLE_GRACE_MS - System.currentTimeMillis()
        if (remaining <= 0) return
        updateSettleJob?.cancel()
        updateSettleJob = scope.launch {
            delay(remaining)
            recoverUpdate()
        }
    }

    private fun observeDaemonSession() {
        scope.launch {
            var previousReady: Attachment? = null
            var previousAttachment: Attachment? = null
            daemonSession.state.collect {
                publish { snapshot ->
                    val session = daemonSession.current
                    val ready = session as? PrimaryDaemonSession.State.Ready
                    val generation = ready?.session?.generation
                    val lastError = when {
                        session is PrimaryDaemonSession.State.Failed ->
                            if (stateLoaded) session.error else snapshot.lastError ?: session.error
                        ready != null && generation != snapshot.daemonGeneration -> ready.status.lastError
                        else -> snapshot.lastError
                    }
                    snapshot.copy(
                        daemonGeneration = generation,
                        daemonAttached = session.attachment != null,
                        daemonStatus = ready?.status,
                        permissions = ready?.permissions,
                        statusText = session.statusText,
                        lastError = lastError,
                    )
                }
                val session = daemonSession.current
                val ready = session as? PrimaryDaemonSession.State.Ready
                if (ready?.session !== previousReady) {
                    openLogs?.collector?.onDaemonChanged()
                    previousReady = ready?.session
                }
                if (session.attachment !== previousAttachment) {
                    previousAttachment = session.attachment
                    if (previousAttachment != null && stateLoaded) recoverUpdate()
                }
            }
        }
    }

    /** Requests pending Companion setup once per process, on the verified attachment. */
    private fun requestCompanionSetup(attachment: Attachment) {
        synchronized(stateLock) {
            synchronized(companionSetupLock) {
                if (daemonSession.readyAttachment() !== attachment || companionSetupJob?.isActive == true) return
                if (!CompanionSetupTrigger.shouldRequest(snapshot.state.companionSetupIntent, companionSetupRequested)) {
                    return
                }
                companionSetupRequested = true
                companionSetupJob = scope.launch { runCompanionSetup(attachment) }
            }
        }
    }

    private suspend fun runCompanionSetup(attachment: Attachment) {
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
        if (message == null) {
            synchronized(stateLock) {
                if (daemonSession.readyAttachment() !== attachment) return
                try {
                    persistState { state -> CompanionSetupTrigger.afterResult(state, result) }
                } catch (failure: RuntimeException) {
                    reportError("保存状态失败：${failure.describe()}", attachment)
                }
            }
        } else {
            Log.w(TAG, "companion setup incomplete: $message")
            reportError(message, attachment)
        }
    }

    private suspend fun pushCurrentPolicy() {
        try {
            daemonSession.pushPolicy()
        } catch (failure: RpcException) {
            if (failure.code != ErrorCode.DISCONNECTED) {
                reportError("推送策略失败：${failure.describe()}")
            }
        }
    }

    private fun requireDaemon(): Attachment =
        daemonSession.readyAttachment() ?: throw RpcException(ErrorCode.UNAVAILABLE, NEEDS_DAEMON)

    private fun setInstallMessage(message: String) {
        publish { it.copy(lastInstallMessage = message) }
    }

    private fun setUpdateMessage(message: String) {
        publish { it.copy(lastUpdateMessage = message) }
    }

    private fun setCompanionRemoveMessage(message: String) {
        publish { it.copy(lastCompanionRemoveMessage = message) }
    }

    private fun setManagedProfileDeleteMessage(message: String) {
        publish { it.copy(lastManagedProfileDeleteMessage = message) }
    }

    /** Publishes one application-list failure as both the status message and the last error. */
    private fun failAppList(prefix: String, failure: Throwable) {
        val message = "$prefix：${failure.describe()}"
        publish { it.copy(lastError = message, lastAppListMessage = message) }
    }

    private fun updateStatusMessage(status: UpdateStatus): String {
        val phase =
            when (status.phase) {
                UpdatePhase.IDLE -> "更新空闲"
                UpdatePhase.INSTALLING ->
                    "正在安装主侧与当前 App（目标版本 ${status.targetVersionCode}）"
                UpdatePhase.INSTALLED ->
                    "已安装主侧与当前 App（目标版本 ${status.targetVersionCode}），等待 daemon 重启"
                UpdatePhase.COMPLETE ->
                    "主侧与当前 App 更新已完成（版本 ${status.targetVersionCode}）"
                UpdatePhase.FAILED -> "更新失败（目标版本 ${status.targetVersionCode}）"
            }
        val detail = status.detail?.takeIf { it.isNotBlank() }
        return if (detail == null) phase else "$phase：$detail"
    }

    private fun companionRemoveMessage(result: CompanionRemoveResult): String =
        when {
            result.failures.isEmpty() -> "主侧 Companion 已移除"
            result.failures.any { it.error.code == ErrorCode.TIMEOUT } ->
                "主侧 Companion 的移除结果未确认"
            else -> "主侧 Companion 移除未完成，${result.failures.size} 项失败"
        }

    private fun managedProfileDeleteMessage(result: ManagedProfileDeleteResult): String =
        when {
            result.failures.isEmpty() -> "managed profile 已删除"
            result.failures.any { it.error.code == ErrorCode.TIMEOUT } ->
                "managed profile 的删除结果未确认"
            else -> "managed profile 删除未完成，${result.failures.size} 项失败"
        }

    private fun reportError(message: String, attachment: Attachment? = null) {
        publish {
            if (attachment == null || daemonSession.readyAttachment() === attachment) {
                it.copy(lastError = message)
            } else {
                it
            }
        }
    }

    private fun publishVpnConfig(state: AppState) {
        val config = vpnConfigOf(state, PendingInstalls.snapshot())
        mutableVpnConfig.value = config
        VpnStateSource.publish(config.takeIf { state.vpnWanted })
    }

    /** Serializes concurrent snapshot changes and listener delivery. */
    private fun publish(transform: (Snapshot) -> Snapshot) {
        synchronized(publishLock) {
            val previous = snapshot
            val next = transform(previous)
            snapshot = next
            mutableSnapshot.value = next
            if (stateLoaded && (previous.state != next.state || mutableVpnConfig.value == null)) {
                publishVpnConfig(next.state)
            }
            listeners.forEach { listener ->
                try {
                    listener.onRuntimeChanged(next)
                } catch (failure: RuntimeException) {
                    Log.w(TAG, "a runtime listener failed: ${failure.describe()}")
                }
            }
        }
    }

    private fun persistVpnWantedNow(wanted: Boolean): Boolean =
        try {
            persistState { state -> state.copy(vpnWanted = wanted) }
            true
        } catch (failure: RuntimeException) {
            reportError("保存 VPN 状态失败：${failure.describe()}")
            false
        }

    /** Reports a work-profile VPN disconnected by Android while its local intent is enabled. */
    private fun observeVpnStops() {
        scope.launch {
            var previous = VpnController.state.value
            VpnController.state.collect { state ->
                if (snapshot.state.vpnWanted && previous.wasLive() && state is VpnState.Stopped) {
                    reportError("工作资料 VPN 已停止，正在检查策略并重试")
                }
                previous = state
            }
        }
    }

    private fun VpnState.wasLive(): Boolean =
        this is VpnState.Starting || this is VpnState.Running || this is VpnState.Failed

    companion object {
        /** One readable line for "there is no daemon that can serve this method". */
        const val NEEDS_DAEMON = "需要 daemon/暂不可用"

        private const val TAG = "ProductRuntime"
        private const val STATUS_DISCONNECTED = "daemon 未连接"

        /** Covers the daemon's main Companion install and its post-install ensure pass. */
        private const val COMPANION_SETUP_TIMEOUT_MS = 600_000L
        /** Covers the exclusive wait, the uninstall observer and the package readback. */
        private const val COMPANION_REMOVE_TIMEOUT_MS = 90_000L
        private const val BYTES_PER_MEGABYTE = 1024L * 1024
        private const val LOGS_REFRESH_INTERVAL_MS = 250L

        /** The unlock broadcast may precede the mount of shared storage by a few seconds. */
        private const val STORAGE_MOUNT_TIMEOUT_MS = 30_000L
        private const val STORAGE_MOUNT_POLL_MS = 200L
    }
}

private fun Exception.isMaintenanceOutcomeUnknown(): Boolean =
    this is RpcException && (code.mayHaveExecuted || code == ErrorCode.PROTOCOL)
