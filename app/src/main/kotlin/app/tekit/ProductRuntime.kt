package app.tekit

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Environment
import android.os.SystemClock
import android.os.UserManager
import android.util.Log
import androidx.core.content.ContextCompat
import app.tekit.bridge.IDaemonService
import app.tekit.catalog.AppListSync
import app.tekit.catalog.OwnedApps
import app.tekit.client.DaemonVersionCheck
import app.tekit.client.DaemonVersionRelation
import app.tekit.install.ClaimedPackage
import app.tekit.install.InstallClaimSettlement
import app.tekit.install.InstallPackageException
import app.tekit.install.ManagedApps
import app.tekit.install.PackageOperations
import app.tekit.install.PendingInstalls
import app.tekit.install.PreparedInstall
import app.tekit.logs.LogBuffer
import app.tekit.logs.LogCollector
import app.tekit.logs.LogDocument
import app.tekit.logs.LogEvent
import app.tekit.logs.LogFilter
import app.tekit.logs.LogLines
import app.tekit.logs.LogSession
import app.tekit.logs.LogView
import app.tekit.logs.LogViewBuilder
import app.tekit.maintenance.TeardownExecution
import app.tekit.maintenance.executeTeardown
import app.tekit.protocol.AppListChangeKey
import app.tekit.protocol.AppListPlan
import app.tekit.protocol.AppListSyncResult
import app.tekit.protocol.DaemonStatus
import app.tekit.protocol.DehydrateParams
import app.tekit.protocol.DevicePolicy
import app.tekit.protocol.DisplayBaselineParams
import app.tekit.protocol.DisplayDensityParams
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.HelloResult
import app.tekit.protocol.HydrateAppsParams
import app.tekit.protocol.HydrateAppsResult
import app.tekit.protocol.HydrationState
import app.tekit.protocol.HydrationStatus
import app.tekit.protocol.IflyLoginState
import app.tekit.protocol.MdmReconcileParams
import app.tekit.protocol.MdmRow
import app.tekit.protocol.Method
import app.tekit.protocol.Methods
import app.tekit.protocol.PermissionSnapshot
import app.tekit.protocol.RpcException
import app.tekit.protocol.StartActivityParams
import app.tekit.protocol.TeardownParams
import app.tekit.protocol.TeardownStep
import app.tekit.protocol.UpdatePhase
import app.tekit.protocol.UpdateStatus
import app.tekit.protocol.describe
import app.tekit.runtime.vpnConfigForState
import app.tekit.state.AppConfig
import app.tekit.state.AppState
import app.tekit.state.AppStateStore
import app.tekit.state.DisplayTrialState
import app.tekit.state.InstallerAppConfig
import app.tekit.state.LogCollectConfig
import app.tekit.update.SelfUpdate
import app.tekit.update.UpdateRecovery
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
import kotlinx.coroutines.currentCoroutineContext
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
 * The App-side owner of product state and of the daemon session.
 *
 * Only the main process constructs it. It loads `app-state.json` once, publishes an immutable
 * [Snapshot] after every change, and drives the session handshake whenever [DaemonRegistry] gains a
 * daemon: `system.hello`, `system.status`, the current policy, then `system.permissions`. The App
 * never calls `system.policy` without a live daemon session.
 *
 * Managed APK install and uninstall run through [installPackage] and [uninstall]; their progress and
 * result are published as [Snapshot.lastInstallMessage].
 */
class ProductRuntime(
    private val store: AppStateStore,
    internal val appContext: Context,
    private val logBufferFile: File,
) {
    data class Snapshot(
        val state: AppState,
        val daemonConnected: Boolean,
        val daemonStatus: DaemonStatus?,
        val permissions: PermissionSnapshot?,
        val statusText: String,
        val lastError: String?,
        val lastInstallMessage: String? = null,
        val lastUpdateMessage: String? = null,
        val lastTeardownMessage: String? = null,
        val lastAppListMessage: String? = null,
        /** A density a recovery pass settled on, so the UI can follow a daemon restart. */
        val displayRecovery: DisplayRecovery? = null,
        /** Whether the persisted state has been loaded and published. */
        val stateLoaded: Boolean = false,
        /** The daemon's read-only hydration state while the App is in the dehydration flow. */
        val hydration: HydrationStatus? = null,
        val hydrationError: String? = null,
    )

    /** One recovered density; [settledAt] tells repeated recoveries of the same dpi apart. */
    data class DisplayRecovery(val density: Int, val settledAt: Long)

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

    /**
     * One `system.restart` in flight: [previous] is the instance that reported the older build.
     *
     * [delivered] and [finished] are guarded by [ProductRuntime.restartLock]; the daemon listener
     * completes [attached] under that lock, so an attach that races the timeout is either returned
     * to the waiting handshake or observed as a normal attach, never lost.
     */
    private class RestartWait(val previous: IDaemonService) {
        val attached = CompletableDeferred<IDaemonService>()
        var delivered: IDaemonService? = null
        var finished = false
    }

    /** The hello/status pair of one handshake, taken before the version decision. */
    private data class HandshakeReply(val hello: HelloResult, val status: DaemonStatus)

    /** An unresolved request, with no peer identity when the intent was read from disk. */
    private class UnconfirmedDehydrate(val daemon: IDaemonService?)

    /** The daemon RPC client; the dock reads recents, task control and snapshots through it too. */
    internal val daemonClient = DaemonClient()
    private val appListSync = AppListSync(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutableVpnConfig = MutableStateFlow<VpnConfig?>(null)
    private val mutableLogs = MutableStateFlow(LogsState())
    private val listeners = CopyOnWriteArraySet<Listener>()
    private val daemonListener = DaemonRegistry.Listener { daemon -> onDaemonChanged(daemon) }
    private var handshakeJob: Job? = null
    private var updateSettleJob: Job? = null
    private var hydrationJob: Job? = null
    private var normalHydrationRetryJob: Job? = null
    private var started = false

    /**
     * Whether `app-state.json` existed when [start] captured it. The installer's appConfig applies
     * only to a fresh install; an existing record is the user's state.
     */
    @Volatile
    private var stateExistedAtStart = false

    /** Completed once [start] published the loaded state; [applyInstallerConfig] waits for it. */
    private val initialStateLoaded = CompletableDeferred<Unit>()

    /** Arbitrates the once-per-process application of the installer appConfig. */
    private val installerConfigLock = Any()

    @Volatile
    private var installerConfigApplied = false

    /** Guards [restartWait] between the handshake coroutine and the binder-thread listener. */
    private val restartLock = Any()

    /** Set while a handshake waits for the instance it restarted; the listener delivers it. */
    private var restartWait: RestartWait? = null

    /** Guards the single dehydrate request of this process. */
    private val dehydrateLock = Any()
    private var dehydrateRequested = false

    /**
     * Peer that received a completion request. A lost reply can be settled by a HYDRATED
     * observation from that peer.
     */
    @Volatile
    private var hydrateCompletionPeer: IDaemonService? = null

    /**
     * Allows a stable HYDRATED observation to settle a suspension intent whose dehydrate receipt
     * is unknown after a failed call or an App restart.
     */
    @Volatile
    private var unconfirmedDehydrate: UnconfirmedDehydrate? = null

    @Volatile
    private var stateLoaded = false

    /**
     * The user's VPN intent, changed only by the Network page's master switch. The startup watch
     * reads it from its own thread; the persisted copy is [AppState.vpnWanted].
     */
    @Volatile
    internal var vpnWanted: Boolean = true
        private set

    /** Serializes the policy writes that follow the switch, so the last user intent wins. */
    private val vpnPolicyLock = Mutex()

    /** Guards every read-modify-write of [snapshot] and the publication that follows it. */
    private val publishLock = Any()

    /** Serializes the store write and its publication, so a snapshot never lags the state file. */
    private val stateLock = Any()

    /** Arbitrates a trial start against recovery; recovery holds it while it runs. */
    private val displayTrialLock = Mutex()

    /**
     * True while the UI owns the trial record of this process.
     *
     * Recovery must not settle a record the UI has just written: the dialog and the persisted
     * record belong to the same live trial until it is confirmed, cancelled or its daemon dies.
     */
    @Volatile
    private var displayTrialLive = false

    private val logsLock = Any()
    private var logsPreparing = false

    private var unlockReceiver: BroadcastReceiver? = null

    @Volatile
    private var openLogs: Logs? = null

    /** Conflated wake-ups for the log page: a noisy capture must not rebuild it per line. */
    private val logsRefresh = Channel<Unit>(Channel.CONFLATED)

    /** Conflated wake-up for the hydration observer's read-only poll. */
    private val hydrationWake = Channel<Unit>(Channel.CONFLATED)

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
        daemonConnected = false,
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

    /** True after [start] loaded the persisted state and published the VPN config. */
    val configLoaded: Boolean get() = stateLoaded

    /**
     * Whether ordinary product behaviour is blocked. The persisted state must be loaded before any
     * normal entry point can decide, and a dehydrated App only runs the hydration flow.
     */
    private fun isBlockedForNormal(): Boolean = !stateLoaded || snapshot.state.notHydrated

    val state: AppState get() = snapshot.state
    val currentState: AppState get() = snapshot.state
    val daemonConnected: Boolean get() = snapshot.daemonConnected
    val daemonStatus: DaemonStatus? get() = snapshot.daemonStatus
    val lastError: String? get() = snapshot.lastError
    val lastInstallMessage: String? get() = snapshot.lastInstallMessage
    val lastUpdateMessage: String? get() = snapshot.lastUpdateMessage
    val lastTeardownMessage: String? get() = snapshot.lastTeardownMessage
    val lastAppListMessage: String? get() = snapshot.lastAppListMessage

    /** The VPN snapshot most recently published to [VpnStateSource]. */
    val vpnConfig: StateFlow<VpnConfig?> = mutableVpnConfig.asStateFlow()

    /** The VPN service's state; the service owns it and the App only observes it. */
    val vpnState: StateFlow<VpnState> get() = VpnController.state
    val kernelReload: StateFlow<KernelReloadState> get() = VpnController.kernelReload

    /**
     * Loads the persisted state off the main thread and arms the daemon and log tracks.
     *
     * The Application calls this from `onCreate`; the state file and the log storage
     * are read on [Dispatchers.IO], and [configLoaded] turns true only after the loaded
     * snapshot is published. The daemon listener is registered afterwards, so a handshake always
     * sees the real state instead of the defaults.
     */
    fun start() {
        if (started) return
        started = true
        // Captured before the first load or write: a missing record is a fresh install, whatever
        // the loaded defaults look like.
        stateExistedAtStart = store.exists()
        scope.launch {
            var loadError: String? = null
            val loaded = try {
                store.load()
            } catch (failure: RuntimeException) {
                loadError = "读取 app-state.json 失败：${failure.describe()}"
                AppState()
            }
            vpnWanted = loaded.vpnWanted
            unconfirmedDehydrate = if (loaded.notHydrated) UnconfirmedDehydrate(daemon = null) else null
            try {
                synchronized(publishLock) {
                    snapshot = Snapshot(
                        state = loaded,
                        daemonConnected = false,
                        daemonStatus = null,
                        permissions = null,
                        statusText = STATUS_DISCONNECTED,
                        lastError = loadError,
                        stateLoaded = true,
                    )
                    // Set before the flow emits, so a collector never sees normal state while
                    // the blocked gate still reports the old flag.
                    stateLoaded = true
                    mutableSnapshot.value = snapshot
                    publishVpnConfig(loaded)
                }
            } finally {
                // Also reached on a failed publication, so a waiting [applyInstallerConfig] never
                // blocks the Activity forever.
                initialStateLoaded.complete(Unit)
            }
            observeVpnStops()
            DaemonRegistry.addListener(daemonListener)
            if (loaded.notHydrated) {
                startHydrationObserver()
            } else {
                recoverUpdate()
                // A trial from an earlier process is settled on start or on the first daemon attach.
                recoverDisplayTrial()
                waitForLogStorage()
            }
        }
    }

    /**
     * Applies the installer's opaque appConfig to a fresh install.
     *
     * [SettingsActivity] calls this before the first frame. The payload is decoded strictly and written
     * only when this process found no `app-state.json` at start, so it never overwrites existing
     * user state; within the process it is applied at most once. A malformed payload is logged and
     * ignored, so the installer itself never fails. Blocking I/O: it waits for the initial state
     * load and writes the state file.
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
        if (snapshot.state.notHydrated) {
            Log.i(TAG, "ignoring installer appConfig: tekit is not hydrated")
            return
        }
        synchronized(installerConfigLock) {
            if (!InstallerAppConfig.shouldApply(stateExistedAtStart, installerConfigApplied)) {
                Log.i(TAG, "installer appConfig already applied")
                return
            }
            installerConfigApplied = true
        }
        Log.i(TAG, "applying the installer appConfig")
        updateState { state -> state.copy(config = config) }
    }

    fun addListener(listener: Listener) {
        listeners.add(listener)
        val current = synchronized(publishLock) { snapshot }
        listener.onRuntimeChanged(current)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    /** Persists a change, publishes it and pushes the derived policy to a live daemon. Blocking I/O. */
    fun updateState(block: (AppState) -> AppState) {
        val next = try {
            persistState(block)
        } catch (failure: RuntimeException) {
            reportError("保存状态失败：${failure.describe()}")
            return
        }
        pushCurrentPolicySoon(next.config)
    }

    /**
     * Persists a state change and publishes it, throwing when the store write fails.
     *
     * A caller that must not continue without the record (a self update) uses this instead of
     * [updateState], which only reports the failure. Blocking I/O.
     */
    internal fun persistState(block: (AppState) -> AppState): AppState =
        synchronized(stateLock) {
            val next = store.update(block)
            publish { it.copy(state = next) }
            next
        }

    /**
     * Persists a config change, publishes it and, when a daemon is attached, pushes the derived
     * [DevicePolicy] with `system.policy`.
     *
     * The config is persisted whether or not a daemon is connected; the next handshake pushes it.
     * A daemon that does not know `system.policy` reports [NEEDS_DAEMON] instead of failing the
     * change. The store write is blocking I/O, so callers run this off the main thread.
     */
    suspend fun updateConfig(block: (AppConfig) -> AppConfig): AppState {
        if (isBlockedForNormal()) {
            throw IllegalStateException("tekit 已暂停，不能修改配置")
        }
        val next = try {
            synchronized(stateLock) {
                val updated = store.update { state -> state.copy(config = block(state.config)) }
                publish { it.copy(state = updated) }
                updated
            }
        } catch (failure: RuntimeException) {
            val message = "保存配置失败：${failure.describe()}"
            reportError(message)
            throw IllegalStateException(message, failure)
        }
        vpnPolicyLock.withLock {
            pushCurrentPolicy(next.config.toDevicePolicy(vpnEnabled = vpnWanted))
        }
        applyLogConfig(next.config.logCollect)
        return next
    }

    /**
     * Runs one daemon method. A missing daemon or a daemon without that method becomes
     * [NEEDS_DAEMON], so the UI shows one readable message instead of an error code.
     */
    suspend fun <P, R> daemonCall(method: Method<P, R>, params: P): R {
        if (isBlockedForNormal()) {
            throw RpcException(ErrorCode.UNAVAILABLE, "tekit 已暂停")
        }
        if (!DaemonRegistry.isConnected()) {
            throw RpcException(ErrorCode.UNAVAILABLE, NEEDS_DAEMON)
        }
        try {
            return daemonClient.call(method, params)
        } catch (failure: RpcException) {
            if (failure.code == ErrorCode.UNKNOWN_METHOD || failure.code == ErrorCode.UNAVAILABLE) {
                throw RpcException(failure.code, NEEDS_DAEMON, failure)
            }
            throw failure
        }
    }

    /**
     * Stops tekit-daemon with `system.stop` and publishes the disconnected state. The stop is marked
     * first, so the daemon's death does not start the automatic activation.
     */
    suspend fun stopDaemon() {
        if (isBlockedForNormal()) {
            throw RpcException(ErrorCode.UNAVAILABLE, "tekit 已暂停")
        }
        val daemon = DaemonRegistry.daemon()
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "daemon 未连接，无法停止")
        try {
            ActivationAttempts.mark(appContext)
            daemonCall(Methods.SystemStop, Unit)
        } catch (failure: RpcException) {
            reportError("停止 daemon 失败：${failure.describe()}")
            throw failure
        }
        handshakeJob?.cancel()
        handshakeJob = null
        publish(currentDaemon = daemon) {
            it.copy(
                daemonConnected = false,
                daemonStatus = null,
                permissions = null,
                statusText = STATUS_DISCONNECTED,
            )
        }
    }

    /**
     * Reads the panel baseline density through `display.baseline(measure = true)`.
     *
     * Returns null when the daemon is missing, predates the method or reports an invalid density;
     * the reason is published as [Snapshot.lastError], with [NEEDS_DAEMON] for the unavailable
     * cases.
     */
    suspend fun displayBaseline(): Int? {
        if (!DaemonRegistry.isConnected()) {
            reportError(NEEDS_DAEMON)
            return null
        }
        val density = try {
            daemonCall(Methods.DisplayBaseline, DisplayBaselineParams(measure = true)).density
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
    suspend fun displayTry(density: Int): Int {
        val trial = try {
            daemonCall(Methods.DisplayTry, DisplayDensityParams(density))
        } catch (failure: RpcException) {
            reportError("调整显示密度失败：${failure.describe()}")
            throw failure
        }
        return trial.previousDensity
    }

    /** Keeps the density of the open trial. */
    suspend fun displayConfirm() {
        try {
            daemonCall(Methods.DisplayConfirm, Unit)
        } catch (failure: RpcException) {
            reportError("确认显示密度失败：${failure.describe()}")
            throw failure
        }
    }

    /** Restores the density from before the open trial. */
    suspend fun displayCancel() {
        try {
            daemonCall(Methods.DisplayCancel, Unit)
        } catch (failure: RpcException) {
            reportError("取消显示密度调整失败：${failure.describe()}")
            throw failure
        }
    }

    /**
     * Persists an opened trial before the daemon is asked to apply it. Blocking I/O.
     *
     * The record is written first so a daemon call whose reply is lost, or a process death right
     * after the call, still has a recovery point. The write and the "the UI owns the record" marker
     * are serialized with the recovery pass, so recovery cannot settle a trial that is being
     * opened.
     */
    suspend fun beginDisplayTrial(
        baseDensity: Int,
        targetDensity: Int,
        startedAt: Long,
    ): DisplayTrialState =
        displayTrialLock.withLock {
            displayTrialLive = true
            try {
                val persisted = persistState { state ->
                    state.copy(
                        display = state.display.trialStarted(baseDensity, targetDensity, startedAt),
                    )
                }
                checkNotNull(persisted.display.trial)
            } catch (failure: RuntimeException) {
                displayTrialLive = false
                throw failure
            }
        }

    /** Persists the confirmed density and gives the trial record back to recovery. Blocking I/O. */
    suspend fun confirmDisplayTrial(targetDensity: Int) {
        try {
            persistState { state ->
                state.copy(display = state.display.trialConfirmed(targetDensity))
            }
        } finally {
            displayTrialLive = false
        }
    }

    /** Persists a cleared trial record and gives it back to recovery. Blocking I/O. */
    suspend fun clearDisplayTrial() {
        try {
            persistState { state -> state.copy(display = state.display.trialCleared()) }
        } finally {
            displayTrialLive = false
        }
    }

    /**
     * Cancels an open density trial from a lifecycle callback without blocking it.
     *
     * The Activity supplies the record it owns. A later trial can replace it while this coroutine
     * waits for the lock. A missing daemon or a failed recovery keeps the record for the next attach.
     */
    fun cancelDisplayTrial(record: DisplayTrialState) {
        scope.launch {
            recoverDisplayTrial(DaemonRegistry.daemon(), abandonedTrial = record)
        }
    }

    /** Stops letting recovery skip the record without changing it; it stays for the next attach. */
    fun releaseDisplayTrial() {
        displayTrialLive = false
    }

    /**
     * Repeats the handshake for a user who asks to connect while a daemon is attached but not
     * usable; a handshake that is still running is left alone.
     */
    fun retryHandshake() {
        if (isBlockedForNormal()) return
        if (handshakeJob?.isActive != true) refresh()
    }

    /** Re-runs the handshake; with no daemon it only re-publishes the disconnected state. */
    fun refresh() {
        if (isBlockedForNormal()) return
        normalHydrationRetryJob?.cancel()
        normalHydrationRetryJob = null
        val daemon = DaemonRegistry.daemon()
        if (daemon == null) {
            handshakeJob?.cancel()
            handshakeJob = null
            publish {
                it.copy(
                    daemonConnected = false,
                    daemonStatus = null,
                    permissions = null,
                    statusText = STATUS_DISCONNECTED,
                )
            }
            return
        }
        handshakeJob?.cancel()
        handshakeJob = scope.launch { handshake(daemon) }
    }

    /**
     * Turns the VPN intent on, pushes the enabled policy and starts the service. The caller obtains
     * the system consent dialog itself; the startup watch keeps the service up from here.
     */
    fun startVpn() {
        if (isBlockedForNormal()) {
            reportError("tekit 已暂停，无法启动 VPN")
            return
        }
        if (!DaemonRegistry.isConnected()) {
            reportError("daemon 未连接，无法启动 VPN")
            return
        }
        scope.launch {
            if (isBlockedForNormal()) return@launch
            vpnPolicyLock.withLock {
                if (isBlockedForNormal()) return@withLock
                if (!DaemonRegistry.isConnected()) {
                    reportError("daemon 未连接，无法启动 VPN")
                    return@withLock
                }
                try {
                    daemonClient.call(
                        Methods.SystemPolicy,
                        snapshot.state.config.toDevicePolicy(vpnEnabled = true),
                    )
                    vpnWanted = true
                    if (!persistVpnWantedNow(true)) {
                        vpnWanted = false
                        daemonClient.call(
                            Methods.SystemPolicy,
                            snapshot.state.config.toDevicePolicy(vpnEnabled = false),
                        )
                        return@withLock
                    }
                    refreshVpnConfig()
                    VpnController.start(appContext)
                } catch (failure: RpcException) {
                    reportError("启动 VPN 失败：${failure.describe()}")
                } catch (failure: RuntimeException) {
                    reportError("启动 VPN 失败：${failure.describe()}")
                }
            }
        }
    }

    /**
     * Turns the VPN intent off: push the off policy, run the one-shot `vpn.restore` op, and stop the
     * service only when it reports no failed item. The op needs a live daemon; this method refuses
     * without one, and a failed op restores the enabled policy so the switch stays on.
     */
    fun disableVpn() {
        if (isBlockedForNormal()) {
            reportError("tekit 已暂停，无法关闭 VPN")
            return
        }
        if (!DaemonRegistry.isConnected()) {
            reportError("daemon 未连接，无法关闭 VPN")
            return
        }
        scope.launch {
            if (isBlockedForNormal()) return@launch
            vpnPolicyLock.withLock {
                if (isBlockedForNormal()) return@withLock
                if (!DaemonRegistry.isConnected()) {
                    reportError("daemon 未连接，无法关闭 VPN")
                    return@withLock
                }
                // Stop the startup watch from starting the service while the restore is running.
                vpnWanted = false
                try {
                    daemonClient.call(
                        Methods.SystemPolicy,
                        snapshot.state.config.toDevicePolicy(vpnEnabled = false),
                    )
                    val result = daemonClient.call(Methods.VpnRestore, Unit)
                    if (result.failures.isNotEmpty()) {
                        restoreEnabledPolicy()
                        val detail = result.failures.joinToString("；") {
                            "${it.step}: ${it.error.message}"
                        }
                        reportError("禁用 VPN 未完成：$detail")
                        return@withLock
                    }
                    if (!persistVpnWantedNow(false)) {
                        restoreEnabledPolicy()
                        return@withLock
                    }
                    stopVpnService()
                } catch (failure: RpcException) {
                    restoreEnabledPolicy()
                    reportError("禁用 VPN 失败：${failure.describe()}")
                }
            }
        }
    }

    /** Best-effort re-enable after a failed disable; the ensure pass re-asserts the gates. */
    private suspend fun restoreEnabledPolicy() {
        if (isBlockedForNormal()) return
        vpnWanted = true
        try {
            daemonClient.call(
                Methods.SystemPolicy,
                snapshot.state.config.toDevicePolicy(vpnEnabled = true),
            )
        } catch (failure: RpcException) {
            Log.w(TAG, "could not restore the enabled VPN policy: ${failure.describe()}")
        }
    }

    /** Stops the service without changing the intent; used after the restore op succeeded. */
    internal fun stopVpnService() {
        if (isBlockedForNormal()) return
        try {
            VpnController.stop(appContext)
        } catch (failure: RuntimeException) {
            reportError("停止 VPN 失败：${failure.describe()}")
        }
    }

    fun reloadVpn() {
        if (isBlockedForNormal()) return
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

    /** Starts or stops capture for [config]; nothing starts before the log buffer is open. */
    private fun applyLogConfig(config: LogCollectConfig) {
        val logs = openLogs ?: return
        if (isBlockedForNormal()) {
            logs.collector.stop()
            return
        }
        logs.collector.start(config)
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
        if (isBlockedForNormal()) return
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
            daemon = daemonClient,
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
        if (!isBlockedForNormal()) applyLogConfig(snapshot.state.config.logCollect)
    }

    /**
     * Republishes the snapshot for the current state. [PendingInstalls] changes between state
     * writes during an install, so the install path calls this after updating that set.
     */
    internal fun refreshVpnConfig() {
        synchronized(publishLock) { publishVpnConfig(snapshot.state) }
    }

    /** Runs `system.repair`; returns false without starting when no daemon session exists. */
    fun repairPermissions(): Boolean {
        if (isBlockedForNormal()) {
            reportError("tekit 已暂停，无法修复权限")
            return false
        }
        val daemon = DaemonRegistry.daemon() ?: run {
            reportError("daemon 未连接，无法修复权限")
            return false
        }
        scope.launch {
            try {
                if (isBlockedForNormal()) return@launch
                val repaired = daemonClient.call(Methods.SystemRepair, Unit)
                publish(currentDaemon = daemon) {
                    it.copy(permissions = repaired, lastError = null)
                }
            } catch (failure: RpcException) {
                if (isCurrent(daemon)) {
                    reportError("修复权限失败：${failure.describe()}")
                }
            }
        }
        return true
    }

    /**
     * Reads the OEM login state through `ifly.login`; the daemon re-reads `cylogin.json` on every
     * call and never caches it.
     */
    suspend fun iflyLogin(): IflyLoginState = daemonCall(Methods.IflyLogin, Unit)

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

    /**
     * Installs one prepared package with the [selected] splits through the daemon. The caller waits;
     * progress and the result are published as [Snapshot.lastInstallMessage] and a failure is
     * rethrown for the UI.
     */
    internal suspend fun installPackage(prepared: PreparedInstall, selected: Set<String>): MdmRow {
        requireDaemon()
        setInstallMessage("正在安装 ${prepared.base.label}…")
        return try {
            val row = ManagedApps.install(this, prepared, selected)
            setInstallMessage("已安装 ${row.name}（${row.packageName}）")
            row
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: InstallPackageException) {
            setInstallMessage(failure.message ?: failure.describe())
            throw failure
        } catch (failure: Exception) {
            setInstallMessage("安装失败：${failure.describe()}")
            throw failure
        }
    }

    /** Uninstalls one managed package; the caller waits and a failure is rethrown for the UI. */
    suspend fun uninstall(packageName: String) {
        requireDaemon()
        setInstallMessage("正在卸载 $packageName…")
        try {
            ManagedApps.uninstall(this, packageName)
            setInstallMessage("已卸载 $packageName")
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            setInstallMessage("卸载失败：${failure.describe()}")
            throw failure
        }
    }

    /**
     * Replaces the App with the APK in [file] through `update.install`. The caller waits; the
     * result is published as [Snapshot.lastUpdateMessage] and a failure is rethrown for the UI.
     *
     * [file] is the composite update package or its first volume. [nextVolume] is asked for each
     * following volume the zstd stream needs and returns the file the user picked. The persisted
     * `update` record is written by [SelfUpdate] before the daemon call, so a process death caused
     * by the package replacement is recovered on the next start.
     */
    suspend fun updateSelf(
        file: File,
        nextVolume: suspend (number: Int) -> File,
    ): UpdateStatus {
        requireDaemon()
        setUpdateMessage("正在安装更新…")
        return try {
            val status = SelfUpdate.installPackage(appContext, this, file, nextVolume)
            setUpdateMessage(updateStatusMessage(status))
            status
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: RpcException) {
            // An executed request keeps INSTALLING; the message must not claim it definitely failed.
            val prefix = if (failure.code.mayHaveExecuted) "更新结果未知" else "更新失败"
            setUpdateMessage("$prefix：${failure.describe()}")
            throw failure
        } catch (failure: Exception) {
            setUpdateMessage("更新失败：${failure.describe()}")
            throw failure
        }
    }

    /**
     * Runs every teardown step and returns the daemon's failure list.
     *
     * The daemon removes tekit itself after a successful reply, so the caller must tell the user
     * that tekit is being removed *before* calling this; the process may die afterwards.
     */
    internal suspend fun teardown(): TeardownExecution =
        PackageOperations.withLock {
            requireDaemon()
            val daemon = DaemonRegistry.daemon()
                ?: throw RpcException(ErrorCode.UNAVAILABLE, NEEDS_DAEMON)
            val plan = TeardownRequest.params(snapshot.state)
            openLogs?.collector?.stop()
            setTeardownMessage("正在卸载…")
            try {
                ActivationAttempts.mark(appContext)
                val execution = executeTeardown(daemonClient, daemon, plan)
                setTeardownMessage(teardownMessage(execution))
                execution
            } catch (failure: CancellationException) {
                setTeardownMessage("卸载结果待确认")
                throw failure
            } catch (failure: RpcException) {
                val prefix = if (failure.code.mayHaveExecuted || failure.code == ErrorCode.PROTOCOL) {
                    "卸载结果待确认"
                } else {
                    "卸载失败"
                }
                setTeardownMessage("$prefix：${failure.describe()}")
                throw failure
            } catch (failure: Exception) {
                setTeardownMessage("卸载失败：${failure.describe()}")
                throw failure
            }
        }

    /**
     * Settles a density trial left by an earlier process, or by a daemon that died with one open.
     *
     * Runs after the state load and in every handshake with a matching daemon. With no daemon the
     * record stays for the next attach. A live trial owned by this process's UI is left alone. The
     * record is cleared only after every daemon call succeeded, so a failure keeps it for the next
     * attach instead of retrying in a loop here.
     */
    private fun recoverDisplayTrial() {
        if (isBlockedForNormal()) return
        scope.launch {
            val daemon = DaemonRegistry.daemon() ?: return@launch
            val failure = recoverDisplayTrial(daemon)
            if (failure != null) reportError(failure)
        }
    }

    /**
     * One recovery pass for [daemon]; returns the message to report, or null on success or no-op.
     *
     * The App supplies the persisted plan. The daemon compares it with the current display and
     * settles recovery under the trial lock. Keep the record until that call succeeds.
     */
    private suspend fun recoverDisplayTrial(
        daemon: IDaemonService?,
        abandonedTrial: DisplayTrialState? = null,
    ): String? =
        displayTrialLock.withLock {
            val display = snapshot.state.display
            if (abandonedTrial != null) {
                if (display.trial != abandonedTrial) return@withLock null
                displayTrialLive = false
            }
            if (isBlockedForNormal()) return@withLock null
            if (displayTrialLive) return@withLock null
            if (daemon == null || !isCurrent(daemon)) return@withLock null
            val plan = display.recoveryPlan() ?: return@withLock null
            val result = try {
                daemonClient.call(Methods.DisplayRecover, plan, expectedDaemon = daemon)
            } catch (failure: RpcException) {
                Log.w(TAG, "display.recover failed: ${failure.describe()}", failure)
                return@withLock "恢复显示密度失败：${failure.describe()}"
            }
            if (!isCurrent(daemon)) return@withLock null
            try {
                persistState { state -> state.copy(display = state.display.trialCleared()) }
            } catch (failure: RuntimeException) {
                Log.w(TAG, "could not persist the recovered display density: ${failure.describe()}", failure)
                return@withLock "保存显示密度状态失败：${failure.describe()}"
            }
            publish {
                it.copy(displayRecovery = DisplayRecovery(result.density, System.nanoTime()))
            }
            Log.i(
                TAG,
                "settled display recovery at ${result.density} dpi, restored=${result.restored}",
            )
            null
        }

    /**
     * Settles an update record left open by a previous process.
     *
     * Only the installed version proves a completed install; an `INSTALLING` record stays open for
     * [UpdateRecovery.SETTLE_GRACE_MS], which covers the daemon's own install timeout, so a daemon
     * that is still installing is never reported as failed. The check runs after the state load,
     * on every daemon attach and once the grace deadline passes; a success that lands later still
     * turns a premature `FAILED` back into `COMPLETE`.
     */
    private fun recoverUpdate() {
        if (isBlockedForNormal()) return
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
                setUpdateMessage("更新已完成（版本 ${persisted.update.targetVersionCode}）")
            UpdatePhase.FAILED ->
                setUpdateMessage("更新失败：${persisted.update.detail ?: "更新未生效"}")
            else -> scheduleUpdateSettle()
        }
    }

    /** Wakes [recoverUpdate] when an open install's grace deadline passes. */
    private fun scheduleUpdateSettle() {
        if (isBlockedForNormal()) return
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

    /**
     * Persists the suspension intent and submits the App-owned package plan to the attached
     * daemon. A receipt acknowledges the transition and carries any failed cleanup items.
     */
    fun dehydrate() = dehydrate(expectedDaemon = null)

    internal fun dehydrateFromActionKey(daemon: IDaemonService) = dehydrate(expectedDaemon = daemon)

    private fun dehydrate(expectedDaemon: IDaemonService?) {
        if (isBlockedForNormal()) {
            reportError("tekit 已暂停，无法再次暂停")
            return
        }
        synchronized(dehydrateLock) {
            if (dehydrateRequested) return
            dehydrateRequested = true
        }
        scope.launch {
            try {
                if (isBlockedForNormal()) return@launch
                if (snapshot.daemonStatus == null) {
                    reportError("daemon 尚未完成握手，无法暂停 tekit")
                    return@launch
                }
                val current = snapshot.state
                if (current.display.trial != null ||
                    current.update.phase == UpdatePhase.INSTALLING ||
                    current.update.phase == UpdatePhase.INSTALLED ||
                    current.installClaims.isNotEmpty() ||
                    PendingInstalls.snapshot().isNotEmpty() ||
                    ActivationController.isRunning()
                ) {
                    reportError("有进行中的操作，无法暂停 tekit")
                    return@launch
                }
                // The suspension needs a daemon that knows the hydration lifecycle. Check that
                // before persisting the flag, because an older daemon would leave the App blocked
                // with no RPC that can end the state.
                val daemon = expectedDaemon ?: DaemonRegistry.daemon()
                if (daemon == null) {
                    reportError("daemon 当前无法开始暂停，请稍后重试")
                    return@launch
                }
                val capability = readHydrationStatus(daemon)
                if (capability == null ||
                    capability.state == HydrationState.HYDRATING ||
                    capability.state == HydrationState.DEHYDRATING ||
                    (expectedDaemon != null && capability.state != HydrationState.HYDRATED)
                ) {
                    reportError("daemon 当前无法开始暂停，请稍后重试")
                    return@launch
                }
                if (!isCurrent(daemon)) {
                    return@launch
                }
                val apps = lifecycleApps(current, PendingInstalls.snapshot())
                try {
                    persistState { state -> state.copy(notHydrated = true) }
                } catch (failure: RuntimeException) {
                    reportError("保存暂停状态失败：${failure.describe()}")
                    return@launch
                }
                onNotHydratedEntered()
                val rejected = try {
                    val result =
                        daemonClient.call(
                            Methods.SystemDehydrate,
                            DehydrateParams(apps, fromActionKey = expectedDaemon != null),
                            expectedDaemon = daemon,
                        )
                    if (result.failures.isNotEmpty()) {
                        reportHydrationError(
                            "暂停未完成：${lifecycleFailures(result.failures)}",
                        )
                    }
                    return@launch
                } catch (failure: RpcException) {
                    reportHydrationError("暂停失败：${failure.describe()}")
                    !failure.code.mayHaveExecuted && failure.code != ErrorCode.PROTOCOL
                } catch (failure: RuntimeException) {
                    reportHydrationError("暂停失败：${failure.describe()}")
                    false
                }
                if (rejected && readHydrationStatus(daemon)?.state == HydrationState.HYDRATED &&
                    clearNotHydratedAndResume(daemon)
                ) {
                    return@launch
                }
                unconfirmedDehydrate = UnconfirmedDehydrate(daemon)
                hydrationWake.trySend(Unit)
            } finally {
                synchronized(dehydrateLock) { dehydrateRequested = false }
            }
        }
    }

    /** Stops every automatic App track before the daemon runs the dehydrate cleanup. */
    private fun onNotHydratedEntered() {
        handshakeJob?.cancel()
        handshakeJob = null
        updateSettleJob?.cancel()
        updateSettleJob = null
        normalHydrationRetryJob?.cancel()
        normalHydrationRetryJob = null
        hydrateCompletionPeer = null
        unconfirmedDehydrate = null
        openLogs?.collector?.stop()
        try {
            VpnController.stop(appContext)
        } catch (failure: RuntimeException) {
            Log.w(TAG, "could not stop the VPN for dehydration: ${failure.describe()}")
        }
        publish {
            it.copy(
                daemonConnected = false,
                daemonStatus = null,
                permissions = null,
                statusText = STATUS_DISCONNECTED,
                hydration = null,
                hydrationError = null,
            )
        }
        startHydrationObserver()
    }

    /**
     * Arms the single read-only hydration observer. It is the only daemon traffic while the App is
     * blocked, apart from the explicit dehydrate request and the hydration recovery calls.
     */
    @Synchronized
    private fun startHydrationObserver() {
        if (!stateLoaded || !snapshot.state.notHydrated) return
        if (hydrationJob?.isActive == true) return
        hydrationJob = scope.launch { observeHydration() }
    }

    /** Makes the waiting page's refresh read the daemon state again without starting hydration. */
    fun refreshHydration() {
        if (!stateLoaded || !snapshot.state.notHydrated) return
        hydrationWake.trySend(Unit)
        startHydrationObserver()
    }

    private suspend fun observeHydration() {
        var hydratedSince: Long? = null
        var observedDaemon: IDaemonService? = null
        while (true) {
            currentCoroutineContext().ensureActive()
            if (!stateLoaded || !snapshot.state.notHydrated) return
            val daemon = DaemonRegistry.daemon()
            if (observedDaemon?.asBinder() != daemon?.asBinder()) {
                hydratedSince = null
                observedDaemon = daemon
            }
            if (daemon == null) {
                if (snapshot.hydration != null) {
                    publish { it.copy(hydration = null) }
                }
                awaitHydrationWake(HYDRATION_POLL_MS)
                continue
            }
            val status = try {
                daemonClient.call(Methods.SystemHydration, Unit, HYDRATION_RPC_TIMEOUT_MS, expectedDaemon = daemon)
            } catch (failure: RpcException) {
                hydratedSince = null
                if (failure.code.isAttachRace()) {
                    awaitHydrationWake(HYDRATION_RETRY_MS)
                    continue
                }
                reportHydrationError("读取 hydrate 状态失败：${failure.describe()}")
                awaitHydrationWake(HYDRATION_POLL_MS)
                continue
            } catch (failure: RuntimeException) {
                hydratedSince = null
                reportHydrationError("读取 hydrate 状态失败：${failure.describe()}")
                awaitHydrationWake(HYDRATION_POLL_MS)
                continue
            }
            if (!isCurrent(daemon)) continue
            if (snapshot.hydration != status) {
                publish { it.copy(hydration = status) }
            }
            when (status.state) {
                HydrationState.HYDRATING -> {
                    hydratedSince = null
                    if (recoverHydration(daemon)) return
                    awaitHydrationWake(HYDRATION_RETRY_MS)
                }
                HydrationState.HYDRATED -> {
                    val unresolved = unconfirmedDehydrate
                    if (hydrateCompletionPeer?.asBinder() == daemon.asBinder()) {
                        hydratedSince = null
                        if (clearNotHydratedAndResume(daemon)) return
                    } else if (unresolved != null &&
                        (unresolved.daemon == null || unresolved.daemon.asBinder() == daemon.asBinder())
                    ) {
                        // A queued request can leave the daemon HYDRATED until it takes the gate.
                        val now = SystemClock.elapsedRealtime()
                        val since = hydratedSince ?: now.also { hydratedSince = now }
                        if (now - since >= HYDRATION_SETTLE_MS) {
                            if (clearNotHydratedAndResume(daemon)) return
                        }
                    }
                    awaitHydrationWake(HYDRATION_POLL_MS)
                }
                HydrationState.DEHYDRATED, HydrationState.DEHYDRATING -> {
                    hydratedSince = null
                    hydrateCompletionPeer = null
                    if (status.state == HydrationState.DEHYDRATED) unconfirmedDehydrate = null
                    awaitHydrationWake(HYDRATION_POLL_MS)
                }
            }
        }
    }

    private suspend fun awaitHydrationWake(timeoutMs: Long) {
        withTimeoutOrNull(timeoutMs) { hydrationWake.receive() }
    }

    /**
     * Stages App-owned policy and rows, then submits the managed-package plan. A clean
     * completion reply or a HYDRATED observation from the completing peer unblocks the App.
     */
    private suspend fun recoverHydration(daemon: IDaemonService): Boolean {
        if (!isBlockedForNormal()) return true
        if (!isCurrent(daemon)) return false
        val state = snapshot.state
        val plan = HydrateAppsParams(lifecycleApps(state, PendingInstalls.snapshot()))
        try {
            daemonClient.call(
                Methods.SystemPolicy,
                state.config.toDevicePolicy(vpnEnabled = state.vpnWanted),
                expectedDaemon = daemon,
            )
        } catch (failure: RpcException) {
            reportHydrationError("恢复策略失败：${failure.describe()}")
            return false
        }
        if (!isCurrent(daemon)) return false
        try {
            OwnedApps.ensure(this, rewriteAll = true, expectedDaemon = daemon)
        } catch (failure: RpcException) {
            reportHydrationError("恢复 MDM 自有行失败：${failure.describe()}")
            return false
        } catch (failure: RuntimeException) {
            reportHydrationError("恢复 MDM 自有行失败：${failure.describe()}")
            return false
        }
        if (!isCurrent(daemon)) return false
        val result = try {
            applyHydratePlan(daemon, plan)
        } catch (failure: RpcException) {
            reportHydrationError("完成恢复失败：${failure.describe()}")
            return false
        }
        if (result.failures.isNotEmpty()) {
            reportHydrationError("恢复受管应用未完成：${lifecycleFailures(result.failures)}")
            return false
        }
        return clearNotHydratedAndResume(daemon)
    }

    private suspend fun applyHydratePlan(daemon: IDaemonService, plan: HydrateAppsParams): HydrateAppsResult {
        val previousPeer = hydrateCompletionPeer
        try {
            val result = requestHydrateCompletion(daemon) {
                daemonClient.call(Methods.SystemHydrateApply, plan, expectedDaemon = daemon)
            }
            if (result.failures.isNotEmpty()) hydrateCompletionPeer = previousPeer
            return result
        } catch (failure: RpcException) {
            if (!failure.canUseLegacyHydrateHandshake()) throw failure
        }
        // The fallback uses the same peer and keeps the complete catalogue preflight.
        val rows = daemonClient.call(Methods.MdmApps, Unit, expectedDaemon = daemon)
            .apps.mapTo(HashSet()) { it.row.packageName }
        val missing = plan.apps.filterNot { it in rows }
        if (missing.isNotEmpty()) {
            throw RpcException(ErrorCode.NOT_FOUND, "MDM 目录缺少受管应用行：${missing.joinToString("、")}")
        }
        val result = daemonClient.call(Methods.SystemHydrateApps, plan, expectedDaemon = daemon)
        if (result.failures.isEmpty()) {
            requestHydrateCompletion(daemon) {
                daemonClient.call(Methods.SystemHydrateComplete, Unit, expectedDaemon = daemon)
            }
        }
        return result
    }

    private suspend fun <T> requestHydrateCompletion(daemon: IDaemonService, request: suspend () -> T): T {
        val previousPeer = hydrateCompletionPeer
        hydrateCompletionPeer = daemon
        return try {
            request()
        } catch (failure: RpcException) {
            if (!failure.code.mayHaveExecuted && failure.code != ErrorCode.PROTOCOL) {
                hydrateCompletionPeer = previousPeer
            }
            throw failure
        }
    }

    private fun clearNotHydratedAndResume(daemon: IDaemonService): Boolean {
        if (!isCurrent(daemon)) return false
        try {
            persistState { state -> state.copy(notHydrated = false) }
        } catch (failure: RuntimeException) {
            reportHydrationError("保存恢复状态失败：${failure.describe()}")
            return false
        }
        hydrateCompletionPeer = null
        unconfirmedDehydrate = null
        publish { it.copy(hydration = null, hydrationError = null) }
        hydrateResume()
        return true
    }

    /** Re-arms the ordinary startup tracks after a controlled clear of the blocked state. */
    private fun hydrateResume() {
        hydrationJob = null
        recoverUpdate()
        recoverDisplayTrial()
        if (openLogs != null) {
            applyLogConfig(snapshot.state.config.logCollect)
        } else {
            waitForLogStorage()
        }
        refresh()
    }

    private fun reportHydrationError(message: String) {
        publish { if (it.state.notHydrated) it.copy(hydrationError = message) else it }
    }

    /** One read-only hydration query; null when the daemon cannot answer it. */
    private suspend fun readHydrationStatus(daemon: IDaemonService): HydrationStatus? =
        try {
            daemonClient.call(Methods.SystemHydration, Unit, HYDRATION_RPC_TIMEOUT_MS, expectedDaemon = daemon)
        } catch (failure: RpcException) {
            Log.w(TAG, "could not read the hydration state: ${failure.describe()}")
            null
        } catch (failure: RuntimeException) {
            Log.w(TAG, "could not read the hydration state: ${failure.describe()}")
            null
        }

    private fun lifecycleFailures(failures: List<app.tekit.protocol.LifecycleFailure>): String =
        failures.joinToString("；") { "${it.step}: ${it.error.message}" }

    private fun onDaemonChanged(daemon: IDaemonService?) {
        if (isBlockedForNormal()) {
            onBlockedDaemonChanged(daemon)
            return
        }
        normalHydrationRetryJob?.cancel()
        normalHydrationRetryJob = null
        openLogs?.collector?.onDaemonChanged(daemon != null)
        // A dead daemon can no longer own a trial; recovery settles its record on the next attach.
        if (daemon == null) displayTrialLive = false
        if (daemon != null && deliverToRestartWait(daemon)) {
            scope.launch { recoverUpdate() }
            return
        }
        val waiting = synchronized(restartLock) { restartWait != null }
        if (waiting) {
            // The restarted instance's old binder died or the old instance re-attached. The
            // waiting handshake owns the next publish instead of a second one starting here.
            return
        }
        handshakeJob?.cancel()
        handshakeJob = null
        if (daemon == null) {
            publish {
                it.copy(
                    daemonConnected = false,
                    daemonStatus = null,
                    permissions = null,
                    statusText = STATUS_DISCONNECTED,
                    lastError = if (it.daemonConnected) null else it.lastError,
                )
            }
            return
        }
        publish(currentDaemon = daemon) {
            it.copy(
                daemonConnected = true,
                daemonStatus = null,
                permissions = null,
                statusText = STATUS_CONNECTING,
            )
        }
        scope.launch { recoverUpdate() }
        handshakeJob = scope.launch { handshake(daemon) }
    }

    /**
     * The daemon attach/death while ordinary behaviour is blocked. It only keeps the read-only
     * hydration observation armed; no handshake, policy or normal session state is published.
     */
    private fun onBlockedDaemonChanged(daemon: IDaemonService?) {
        if (daemon == null) displayTrialLive = false
        handshakeJob?.cancel()
        handshakeJob = null
        if (daemon == null && snapshot.hydration != null) {
            publish { it.copy(hydration = null) }
        }
        startHydrationObserver()
    }

    /**
     * Hands [daemon] to the handshake that waits for its restarted instance.
     *
     * Returns false for the normal attach path: there is no wait, the wait already timed out, or
     * this is the old instance re-attaching. Completion happens under [restartLock] so the waiter
     * either receives the attachment or sees it as a normal attach on its next registry event.
     */
    private fun deliverToRestartWait(daemon: IDaemonService): Boolean =
        synchronized(restartLock) {
            val wait = restartWait ?: return false
            if (wait.finished || daemon.asBinder() === wait.previous.asBinder()) return false
            wait.delivered = daemon
            wait.attached.complete(daemon)
            restartWait = null
            true
        }

    /**
     * Runs the hello/status pair of the initial handshake. The daemon publishes its App session only
     * after `BridgeProvider.attach()` returns, so a handshake started from inside that provider call
     * can see PERMISSION_DENIED or UNAVAILABLE for a few milliseconds. Both methods are idempotent;
     * retry only those two codes, up to [MAX_HANDSHAKE_RETRIES] times, 200 ms apart.
     */
    private suspend fun handshakeReply(): HandshakeReply {
        var lastFailure: RpcException? = null
        for (attempt in 0..MAX_HANDSHAKE_RETRIES) {
            try {
                val hello = daemonClient.call(Methods.SystemHello, Unit)
                if (hello.protocolVersion != Endpoints.PROTOCOL_VERSION) {
                    throw RpcException(
                        ErrorCode.PROTOCOL,
                        "daemon protocol ${hello.protocolVersion} does not match ${Endpoints.PROTOCOL_VERSION}",
                    )
                }
                return HandshakeReply(hello, daemonClient.call(Methods.SystemStatus, Unit))
            } catch (failure: RpcException) {
                if (!failure.code.isAttachRace()) throw failure
                lastFailure = failure
                if (attempt < MAX_HANDSHAKE_RETRIES) {
                    delay(HANDSHAKE_RETRY_DELAY_MS)
                }
            }
        }
        throw lastFailure ?: RpcException(ErrorCode.INTERNAL, "the daemon handshake made no attempt")
    }

    /**
     * Runs one daemon handshake. A daemon that reports an older build is restarted once, then the
     * handshake repeats against the replacement; neither a newer daemon nor a replacement that is
     * still older is retried, so a version mismatch can never become a restart loop.
     */
    private suspend fun handshake(daemon: IDaemonService, allowRestart: Boolean = true) {
        if (isBlockedForNormal()) return
        val reply = try {
            handshakeReply()
        } catch (failure: RpcException) {
            if (isBlockedForNormal()) return
            publish(currentDaemon = daemon) {
                it.copy(
                    daemonConnected = true,
                    daemonStatus = null,
                    permissions = null,
                    statusText = STATUS_HANDSHAKE_FAILED,
                    lastError = "连接 daemon 失败：${failure.describe()}",
                )
            }
            return
        }
        if (isBlockedForNormal()) return
        when (DaemonVersionCheck.relation(reply.hello.daemonVersionCode)) {
            DaemonVersionRelation.DAEMON_NEWER ->
                publishVersionMismatch(
                    daemon,
                    reply.status,
                    "daemon 版本 ${reply.hello.daemonVersionCode} 高于 App 版本 " +
                        "${DaemonVersionCheck.appCode}；版本回退不受支持，daemon 未重启",
                )
            DaemonVersionRelation.DAEMON_OLDER -> {
                if (!allowRestart) {
                    publishVersionMismatch(
                        daemon,
                        reply.status,
                        "daemon 重启后版本仍为 ${reply.hello.daemonVersionCode}，低于 App 版本 " +
                            "${DaemonVersionCheck.appCode}；请重新安装 tekit",
                    )
                    return
                }
                val restarted = restartOlderDaemon(daemon, reply)
                if (restarted != null) handshake(restarted, allowRestart = false)
            }
            DaemonVersionRelation.MATCH -> runHandshakeSteps(daemon, reply.status)
        }
    }

    /**
     * Restarts [daemon] because it reports an older build and waits for the replacement to attach.
     *
     * The wait is armed before `system.restart` is sent, so the replacement's attach cannot be
     * missed and the old binder's death during the call cannot cancel this handshake: the daemon
     * listener delivers both events here instead of starting another handshake. The daemon answers
     * after the new instance asked for the instance lock and then exits, so the new instance
     * attaches shortly after the reply. Returns the replacement attachment, or null after
     * publishing the failure; the caller must not restart again. A replacement that attaches later
     * gets its own handshake from the daemon listener.
     */
    private suspend fun restartOlderDaemon(
        daemon: IDaemonService,
        reply: HandshakeReply,
    ): IDaemonService? {
        if (isBlockedForNormal()) return null
        val wait = RestartWait(daemon)
        synchronized(restartLock) { restartWait = wait }
        publish(currentDaemon = daemon) {
            it.copy(
                daemonConnected = true,
                daemonStatus = reply.status,
                permissions = null,
                statusText =
                    "daemon 版本 ${reply.hello.daemonVersionCode} 低于 App 版本 " +
                        "${DaemonVersionCheck.appCode}，正在重启…",
                lastError = null,
            )
        }
        var restartFailure: RpcException? = null
        val waited = try {
            daemonClient.call(Methods.SystemRestart, Unit, RESTART_RPC_TIMEOUT_MS)
            withTimeoutOrNull(RESTART_ATTACH_TIMEOUT_MS) { wait.attached.await() }
        } catch (failure: RpcException) {
            restartFailure = failure
            null
        } finally {
            // Also reached on cancellation; the registry then treats a later attach normally.
            finishRestartWait(wait)
        }
        val replacement = restartedDaemon(wait) ?: waited
        if (replacement != null) return replacement
        val failure = restartFailure
        if (failure != null) {
            publishRestartFailure(daemon, reply.status, "重启 daemon 失败：${failure.describe()}")
        } else {
            publishRestartFailure(
                daemon,
                reply.status,
                "daemon 重启后 ${RESTART_ATTACH_TIMEOUT_MS / 1000} 秒内未重新连接；版本 " +
                    "${reply.hello.daemonVersionCode} 低于 App 版本 ${DaemonVersionCheck.appCode}",
            )
        }
        return null
    }

    /** Stops accepting a replacement for [wait]; the registry handles later attaches normally. */
    private fun finishRestartWait(wait: RestartWait) {
        synchronized(restartLock) {
            wait.finished = true
            if (restartWait === wait) restartWait = null
        }
    }

    /** The replacement delivered before [wait] finished, if any. */
    private fun restartedDaemon(wait: RestartWait): IDaemonService? =
        synchronized(restartLock) { wait.delivered }

    /** Publishes a daemon build this App cannot drive, keeping its status for the UI. */
    private fun publishVersionMismatch(
        daemon: IDaemonService,
        status: DaemonStatus,
        message: String,
    ) {
        publish(currentDaemon = daemon) {
            it.copy(
                daemonConnected = true,
                daemonStatus = status,
                permissions = null,
                statusText = STATUS_VERSION_MISMATCH,
                lastError = message,
            )
        }
    }

    /**
     * Publishes a failed or timed-out restart. A replacement that attached meanwhile owns the
     * state; otherwise the snapshot reports whether the old daemon is still attached.
     */
    private fun publishRestartFailure(
        daemon: IDaemonService,
        status: DaemonStatus,
        message: String,
    ) {
        publish { snapshot ->
            val current = DaemonRegistry.daemon()
            if (current != null && current.asBinder() !== daemon.asBinder()) {
                snapshot
            } else {
                snapshot.copy(
                    daemonConnected = current != null,
                    daemonStatus = if (current != null) status else null,
                    permissions = null,
                    statusText = if (current != null) {
                        STATUS_VERSION_MISMATCH
                    } else {
                        STATUS_DISCONNECTED
                    },
                    lastError = message,
                )
            }
        }
    }

    /**
     * The policy, permission, reconcile and display-recovery steps of a handshake with a matching
     * daemon build.
     */
    private suspend fun runHandshakeSteps(daemon: IDaemonService, status: DaemonStatus) {
        if (!isCurrentAndNormal(daemon)) return
        var permissions: PermissionSnapshot? = null
        var failure: String? = null
        vpnPolicyLock.withLock {
            try {
                daemonClient.call(
                    Methods.SystemPolicy,
                    snapshot.state.config.toDevicePolicy(vpnEnabled = vpnWanted),
                )
            } catch (error: RpcException) {
                if (error.code != ErrorCode.UNKNOWN_METHOD) {
                    failure = "推送策略失败：${error.describe()}"
                }
            }
            try {
                permissions = daemonClient.call(Methods.SystemPermissions, Unit)
            } catch (error: RpcException) {
                if (error.code != ErrorCode.UNKNOWN_METHOD) {
                    failure = "读取权限状态失败：${error.describe()}"
                }
            }
        }
        if (!isCurrentAndNormal(daemon)) return
        var mdmNote: String? = null
        try {
            mdmNote = reconcileMdm(daemon)
        } catch (error: RpcException) {
            if (error.code != ErrorCode.UNKNOWN_METHOD) {
                if (mdmStateUsed()) {
                    failure = "结算 MDM 目录失败：${error.describe()}"
                } else {
                    Log.w(TAG, "mdm.reconcile is unavailable: ${error.describe()}")
                }
            }
        }
        if (!isCurrentAndNormal(daemon)) return
        try {
            OwnedApps.ensure(this)
        } catch (error: RpcException) {
            if (error.code != ErrorCode.UNKNOWN_METHOD) {
                failure = failure ?: "同步 MDM 自有行失败：${error.describe()}"
            }
        } catch (error: RuntimeException) {
            failure = failure ?: "同步 MDM 自有行失败：${error.describe()}"
        }
        if (!isCurrentAndNormal(daemon)) return
        if (status.cgroupDetached) {
            cleanupEngineerModeTasks()
        } else {
            Log.w(
                TAG,
                "daemon is still in the launcher cgroup; keeping the engineering-mode task",
            )
        }
        if (!isCurrentAndNormal(daemon)) return
        val hydrationFailure = ensureHydrationComplete(daemon)
        if (!isCurrentAndNormal(daemon)) return
        if (hydrationFailure != null) {
            publish(currentDaemon = daemon) {
                it.copy(
                    daemonConnected = true,
                    daemonStatus = null,
                    permissions = permissions,
                    statusText = STATUS_HYDRATING,
                    lastError = hydrationFailure,
                )
            }
            scheduleNormalHydrationRetry(daemon)
            return
        }
        val recoveryFailure = recoverDisplayTrial(daemon)
        if (!isCurrentAndNormal(daemon)) return
        publish(currentDaemon = daemon) {
            it.copy(
                daemonConnected = true,
                daemonStatus = status,
                permissions = permissions,
                statusText = "daemon 已连接（${status.state}，pid ${status.pid}）",
                lastError = failure ?: recoveryFailure ?: mdmNote ?: status.lastError,
            )
        }
    }

    /**
     * The ordinary App can attach to a daemon that Companion recovery started in `HYDRATING`. Its normal
     * handshake calls are allowed in that state, so the App finishes the transition here without
     * `hydrateApps`: its packages were never hidden by this path. Returns a message when the daemon
     * is not safely usable, so the caller keeps the UI out of the fully connected state and retries.
     */
    private suspend fun ensureHydrationComplete(daemon: IDaemonService): String? {
        if (!isCurrentAndNormal(daemon)) return null
        val hydration = try {
            daemonClient.call(Methods.SystemHydration, Unit, HYDRATION_RPC_TIMEOUT_MS)
        } catch (failure: RpcException) {
            if (failure.code == ErrorCode.UNKNOWN_METHOD) return null
            return "读取 hydrate 状态失败：${failure.describe()}"
        } catch (failure: RuntimeException) {
            return "读取 hydrate 状态失败：${failure.describe()}"
        }
        return when (hydration.state) {
            HydrationState.HYDRATED -> null
            HydrationState.HYDRATING -> {
                if (!isCurrentAndNormal(daemon)) return null
                try {
                    daemonClient.call(Methods.SystemHydrateComplete, Unit)
                    null
                } catch (failure: RpcException) {
                    "完成 hydrate 失败：${failure.describe()}"
                } catch (failure: RuntimeException) {
                    "完成 hydrate 失败：${failure.describe()}"
                }
            }
            HydrationState.DEHYDRATING, HydrationState.DEHYDRATED ->
                "daemon 处于 ${hydration.state}，无法开始正常控制"
        }
    }

    private fun scheduleNormalHydrationRetry(daemon: IDaemonService) {
        if (isBlockedForNormal()) return
        normalHydrationRetryJob?.cancel()
        normalHydrationRetryJob = scope.launch {
            delay(NORMAL_HYDRATION_RETRY_MS)
            normalHydrationRetryJob = null
            if (isBlockedForNormal() || !isCurrent(daemon)) return@launch
            if (handshakeJob?.isActive == true) return@launch
            refresh()
        }
    }

    /**
     * Settles the persisted install claims, then reconciles the OEM catalogue for the packages
     * tekit manages. Runs after the policy and permission steps of the handshake.
     *
     * The daemon deletes the rows of packages in `scope` that are not managed, never tekit's own
     * row, and reports managed packages without a row as `missing`. On success the local scope
     * collapses to the managed packages plus the claims that are still open; managed packages are
     * never dropped here. Returns the message to report for missing rows.
     */
    private suspend fun reconcileMdm(daemon: IDaemonService): String? =
        PackageOperations.withLock {
            if (!isCurrentAndNormal(daemon)) return@withLock null
            settleInstallClaims()
            val state = snapshot.state
            // An open claim's row is not an orphan: its install may still commit, and mdmservice
            // uninstalls a package whose row is missing. Only settled scope packages are deletable.
            val openClaims = state.installClaims.mapTo(HashSet()) { it.packageName }
            val result = daemonClient.call(
                Methods.MdmReconcile,
                MdmReconcileParams(
                    scope = state.mdmScope.filterNot { it in openClaims }.distinct(),
                    managed = state.managedApps.distinct(),
                ),
                expectedDaemon = daemon,
            )
            if (!isCurrentAndNormal(daemon)) return@withLock null
            val beforeCollapse = snapshot.state
            if (beforeCollapse.collapsedMdmScope() != beforeCollapse.mdmScope) {
                persistState { current -> current.copy(mdmScope = current.collapsedMdmScope()) }
            }
            Log.i(
                TAG,
                "mdm.reconcile: deleted ${result.deleted}, rows ${result.rows}, " +
                    "missing ${result.missing.size}",
            )
            if (result.missing.isEmpty()) null
            else "MDM 目录缺少已管理应用：${result.missing.joinToString("、")}"
        }

    /** Whether tekit ever wrote MDM state; only then is a reconcile failure worth reporting. */
    private fun mdmStateUsed(): Boolean {
        val state = snapshot.state
        return state.mdmScope.isNotEmpty() ||
            state.managedApps.isNotEmpty() ||
            state.installClaims.isNotEmpty()
    }

    /** Applies the local claim settlement; the reconcile call then works from the settled state. */
    private fun settleInstallClaims() {
        val settlement = InstallClaimSettlement.settle(
            claims = snapshot.state.installClaims,
            now = System.currentTimeMillis(),
            installed = ::installedVersionOf,
        )
        if (settlement.settled.isEmpty()) return
        try {
            persistState { state ->
                state.copy(
                    managedApps = state.managedApps.withPackages(settlement.managed),
                    installClaims = state.installClaims.filterNot { it in settlement.settled },
                )
            }
        } catch (failure: RuntimeException) {
            reportError("保存安装结算结果失败：${failure.describe()}")
            return
        }
        settlement.settled.forEach { PendingInstalls.remove(it.packageName) }
        settlement.managed.forEach(PendingInstalls::remove)
    }

    private fun installedVersionOf(packageName: String): ClaimedPackage =
        try {
            @Suppress("DEPRECATION")
            val info = appContext.packageManager.getPackageInfo(packageName, 0)
            ClaimedPackage.Installed(info.longVersionCode.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        } catch (failure: PackageManager.NameNotFoundException) {
            ClaimedPackage.Missing
        } catch (failure: RuntimeException) {
            Log.w(TAG, "could not read the installed version of $packageName: ${failure.describe()}")
            ClaimedPackage.Unknown
        }

    private fun List<String>.withPackages(packages: List<String>): List<String> {
        val additions = packages.filter { it.isNotBlank() && it !in this }
        return if (additions.isEmpty()) this else this + additions
    }

    /** The MDM scope after a successful reconcile: every managed package plus every open claim. */
    private fun AppState.collapsedMdmScope(): List<String> =
        (managedApps + installClaims.map { it.packageName })
            .map(String::trim)
            .filter(String::isNotEmpty)
            .distinct()

    /**
     * Removes the vendor engineering-mode task that activation opened.
     *
     * Only called when the daemon reports `cgroupDetached`: `tasks.remove` kills the task's process
     * group, and a daemon still in the launcher's cgroup would be killed with it. When detach
     * failed, the task is kept so the daemon stays alive; the user or a later cleanup can remove it.
     *
     * The daemon's recents list is authoritative and `tasks.remove` finishes the task's activities,
     * so a later user or app cannot resume it. Best effort: an unreachable daemon leaves the task
     * alone instead of failing the handshake.
     */
    private suspend fun cleanupEngineerModeTasks() {
        val tasks = try {
            daemonClient.recentTasks().tasks
        } catch (failure: RpcException) {
            Log.w(TAG, "could not read recents for the activation cleanup: ${failure.describe()}")
            return
        }
        for (task in tasks) {
            if (task.packageName != Endpoints.ENGINEER_MODE_PACKAGE) continue
            try {
                daemonClient.taskRemove(task.taskId)
                Log.i(TAG, "removed the vendor engineering-mode task ${task.taskId}")
            } catch (failure: RpcException) {
                Log.w(
                    TAG,
                    "could not remove the engineering-mode task ${task.taskId}: ${failure.describe()}",
                )
            }
        }
    }

    /** Pushes the current VPN intent with [config] off the main thread, serialized with the switch. */
    private fun pushCurrentPolicySoon(config: AppConfig) {
        if (isBlockedForNormal()) return
        scope.launch {
            vpnPolicyLock.withLock {
                pushCurrentPolicy(config.toDevicePolicy(vpnEnabled = vpnWanted))
            }
        }
    }

    /** Pushes [policy] before [updateConfig] returns; the config itself is already persisted. */
    private suspend fun pushCurrentPolicy(policy: DevicePolicy) {
        if (isBlockedForNormal()) return
        if (!DaemonRegistry.isConnected()) return
        try {
            daemonClient.call(Methods.SystemPolicy, policy)
        } catch (failure: RpcException) {
            reportError(
                when (failure.code) {
                    ErrorCode.UNKNOWN_METHOD, ErrorCode.UNAVAILABLE -> "策略未推送：$NEEDS_DAEMON"
                    else -> "推送策略失败：${failure.describe()}"
                },
            )
        }
    }

    private fun isCurrent(daemon: IDaemonService): Boolean =
        DaemonRegistry.daemon()?.asBinder() === daemon.asBinder()

    private fun isCurrentAndNormal(daemon: IDaemonService): Boolean =
        !isBlockedForNormal() && isCurrent(daemon)

    private fun requireDaemon() {
        if (isBlockedForNormal()) {
            throw RpcException(ErrorCode.UNAVAILABLE, "tekit 已暂停")
        }
        if (DaemonRegistry.daemon() == null) {
            throw RpcException(ErrorCode.UNAVAILABLE, "tekit-daemon is not connected")
        }
    }

    private fun setInstallMessage(message: String) {
        publish { it.copy(lastInstallMessage = message) }
    }

    private fun setUpdateMessage(message: String) {
        publish { it.copy(lastUpdateMessage = message) }
    }

    private fun setTeardownMessage(message: String) {
        publish { it.copy(lastTeardownMessage = message) }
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
                UpdatePhase.INSTALLING -> "正在安装更新（目标版本 ${status.targetVersionCode}）"
                UpdatePhase.INSTALLED ->
                    "已安装更新（目标版本 ${status.targetVersionCode}），等待 daemon 重启"
                UpdatePhase.COMPLETE -> "更新已完成（版本 ${status.targetVersionCode}）"
                UpdatePhase.FAILED -> "更新失败（目标版本 ${status.targetVersionCode}）"
            }
        val detail = status.detail?.takeIf { it.isNotBlank() }
        return if (detail == null) phase else "$phase：$detail"
    }

    private fun teardownMessage(execution: TeardownExecution): String =
        when {
            execution.result.failures.isNotEmpty() -> "卸载未完成，${execution.result.failures.size} 项需要检查"
            execution.selfRemovalPending -> "卸载请求已受理，等待系统确认"
            else -> "卸载已完成"
        }

    private fun reportError(message: String) {
        publish { it.copy(lastError = message) }
    }

    private fun publishVpnConfig(state: AppState) {
        // A dehydrated App must not hand a VPN configuration to a sticky service that may restart
        // without a fresh policy; the service keeps its null state until ordinary control resumes.
        val config = vpnConfigForState(state, PendingInstalls.snapshot())
        mutableVpnConfig.value = config
        VpnStateSource.publish(config)
    }

    /**
     * Publishes one snapshot change.
     *
     * The read-modify-write runs under [publishLock], so concurrent publishers from binder, IO and
     * UI threads cannot overwrite a newer field with a value computed from an older snapshot; a
     * handshake result that would revive `daemonConnected` after the daemon died is dropped because
     * [currentDaemon] is re-checked inside the same lock. The VPN config and the listeners are
     * notified under that lock, so they observe the same order as [snapshotFlow].
     */
    private fun publish(
        currentDaemon: IDaemonService? = null,
        transform: (Snapshot) -> Snapshot,
    ) {
        synchronized(publishLock) {
            if (currentDaemon != null && !isCurrent(currentDaemon)) return
            val next = transform(snapshot)
            snapshot = next
            mutableSnapshot.value = next
            publishVpnConfig(next.state)
            listeners.forEach { listener ->
                try {
                    listener.onRuntimeChanged(next)
                } catch (failure: RuntimeException) {
                    Log.w(TAG, "a runtime listener failed: ${failure.describe()}")
                }
            }
        }
    }

    private suspend fun persistVpnWantedNow(wanted: Boolean): Boolean =
        try {
            persistState { state -> state.copy(vpnWanted = wanted) }
            true
        } catch (failure: RuntimeException) {
            reportError("保存 VPN 状态失败：${failure.describe()}")
            false
        }

    /**
     * Reports a VPN that the system or another app revoked. The intent stays on: the startup watch
     * keeps retrying while the ensurer maintains the VPN gates.
     */
    private fun observeVpnStops() {
        scope.launch {
            var previous = VpnController.state.value
            VpnController.state.collect { state ->
                if (vpnWanted && !isBlockedForNormal() && previous.wasLive() && state is VpnState.Stopped) {
                    reportError("VPN 已被系统或其它应用断开；正在重试")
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
        private const val STATUS_CONNECTING = "正在连接 daemon…"
        private const val STATUS_HANDSHAKE_FAILED = "daemon 已连接（握手失败）"
        private const val STATUS_HYDRATING = "daemon 正在完成 hydration…"
        private const val STATUS_VERSION_MISMATCH = "daemon 版本不匹配"
        private const val MAX_HANDSHAKE_RETRIES = 3
        private const val HANDSHAKE_RETRY_DELAY_MS = 200L
        private const val RESTART_RPC_TIMEOUT_MS = Methods.RESTART_TIMEOUT_MS + 10_000L
        private const val RESTART_ATTACH_TIMEOUT_MS = 20_000L
        private const val BYTES_PER_MEGABYTE = 1024L * 1024
        private const val LOGS_REFRESH_INTERVAL_MS = 250L

        private const val HYDRATION_POLL_MS = 1_000L
        /** Outlasts the daemon's five-second exclusive gate wait. */
        private const val HYDRATION_SETTLE_MS = 6_000L
        private const val HYDRATION_RETRY_MS = 2_000L
        private const val HYDRATION_RPC_TIMEOUT_MS = 10_000L
        private const val NORMAL_HYDRATION_RETRY_MS = 5_000L

        /** The unlock broadcast may precede the mount of shared storage by a few seconds. */
        private const val STORAGE_MOUNT_TIMEOUT_MS = 30_000L
        private const val STORAGE_MOUNT_POLL_MS = 200L
    }
}

private fun ErrorCode.isAttachRace(): Boolean =
    this == ErrorCode.PERMISSION_DENIED || this == ErrorCode.UNAVAILABLE

/** Daemons with the two-step handshake reject unknown methods at their HYDRATING gate. */
internal fun RpcException.canUseLegacyHydrateHandshake(): Boolean =
    code == ErrorCode.UNKNOWN_METHOD ||
        (code == ErrorCode.UNAVAILABLE &&
            message == "${Methods.SystemHydrateApply.name} is not available while tekit-daemon is HYDRATING")

/**
 * The packages tekit owns and hands to the lifecycle calls: the managed and scoped packages, the
 * open install claims and the in-flight installs, without tekit itself.
 */
internal fun lifecycleApps(state: AppState, pendingInstalls: Set<String>): List<String> =
    (state.managedApps +
        state.mdmScope +
        state.installClaims.map { it.packageName } +
        pendingInstalls)
        .map(String::trim)
        .filter(String::isNotEmpty)
        .filter { it != Endpoints.APP_PACKAGE }
        .distinct()

/**
 * The teardown request the App sends: every step, the managed packages and the full MDM scope.
 *
 * `mdmPackages` is the union of the MDM scope and the managed packages so a row left by an earlier
 * install is removed too; duplicates collapse because the daemon deletes one row per package.
 */
internal object TeardownRequest {
    fun params(state: AppState): TeardownParams =
        TeardownParams(
            steps = TeardownStep.entries,
            managedApps = state.managedApps,
            mdmPackages = (state.mdmScope + state.managedApps).distinct(),
        )
}
