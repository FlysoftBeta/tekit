package app.tekit

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import app.tekit.bridge.IDaemonService
import app.tekit.catalog.CatalogueReconciliation
import app.tekit.catalog.OwnedApps
import app.tekit.client.DaemonHandshakeCoordinator
import app.tekit.client.DaemonSession
import app.tekit.client.DevicePolicyUpdates
import app.tekit.client.isAttachRace
import app.tekit.install.InstallOperations
import app.tekit.install.PackageOperations
import app.tekit.install.PendingInstalls
import app.tekit.logs.LogFilter
import app.tekit.logs.LogRuntime
import app.tekit.maintenance.ManualUninstall
import app.tekit.maintenance.PackageMaintenance
import app.tekit.protocol.DaemonStatus
import app.tekit.protocol.DehydrateParams
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.HydrateAppsParams
import app.tekit.protocol.HydrateAppsResult
import app.tekit.protocol.HydrationState
import app.tekit.protocol.HydrationStatus
import app.tekit.protocol.IflyLoginState
import app.tekit.protocol.Method
import app.tekit.protocol.Methods
import app.tekit.protocol.PermissionSnapshot
import app.tekit.protocol.FloatingAvailability
import app.tekit.dock.FloatingWindows
import app.tekit.protocol.RpcException
import app.tekit.protocol.SprdStartupStatus
import app.tekit.protocol.StartActivityParams
import app.tekit.protocol.UpdatePhase
import app.tekit.protocol.describe
import app.tekit.runtime.ConfigOperations
import app.tekit.runtime.DisplayOperations
import app.tekit.runtime.vpnConfigForState
import app.tekit.state.AppConfig
import app.tekit.state.AppState
import app.tekit.state.AppStateStore
import app.tekit.state.InstallerAppConfig
import app.tekit.update.SelfUpdateOperations
import app.tekit.vpn.KernelReloadState
import app.tekit.vpn.VpnConfig
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnState
import app.tekit.vpn.VpnStateSource
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The App-side owner of product state and of the daemon session.
 *
 * Only the main process constructs it. It loads `app-state.json` once, publishes an immutable
 * [Snapshot] after every change, and drives the session handshake whenever [DaemonRegistry] gains a
 * daemon: `system.hello`, `system.status`, the current policy, then `system.permissions`. The App
 * sends policy only with a live daemon session.
 */
class ProductRuntime(
    private val store: AppStateStore,
    internal val appContext: Context,
    logBufferFile: File,
) {
    data class Snapshot(
        val state: AppState,
        val daemonConnected: Boolean,
        val daemonStatus: DaemonStatus?,
        val permissions: PermissionSnapshot?,
        val statusText: String,
        val lastError: String?,
        /** Whether the persisted state has been loaded and published. */
        val stateLoaded: Boolean = false,
        /** The daemon's read-only hydration state observed while the App reports itself not hydrated. */
        val hydration: HydrationStatus? = null,
        val hydrationError: String? = null,
        val floating: FloatingAvailability? = null,
    )

    fun interface Listener {
        fun onRuntimeChanged(snapshot: Snapshot)
    }

    /** A dehydrate request sent to [daemon] whose receipt is unknown. */
    private class UnconfirmedDehydrate(val daemon: IDaemonService)

    /** The daemon RPC client; the dock reads recents, task control and snapshots through it too. */
    internal val daemonClient = DaemonClient()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val operationScope = CoroutineScope(scope.coroutineContext + Dispatchers.Main.immediate)
    internal val floatingWindows by lazy { FloatingWindows(this, operationScope) }
    internal val installOperations by lazy {
        InstallOperations(appContext.applicationContext, this, operationScope)
    }
    internal val selfUpdates by lazy { SelfUpdateOperations(this, operationScope) }
    internal val packageMaintenance by lazy { PackageMaintenance(this, operationScope) }
    internal val displayOperations by lazy { DisplayOperations(this, operationScope) }
    internal val configOperations by lazy { ConfigOperations(appContext, operationScope) }
    internal val manualUninstall by lazy { ManualUninstall() }
    internal val consoleOperationBusy: Boolean
        get() = selfUpdates.state.value.isRunning || packageMaintenance.state.value.busy ||
            displayOperations.state.value.busy || manualUninstall.state.value.active

    internal class OperationMessage(val text: String)

    private val mutableOperationMessage = MutableStateFlow<OperationMessage?>(null)
    internal val operationMessage = mutableOperationMessage.asStateFlow()

    internal fun showOperationMessage(text: String) {
        mutableOperationMessage.value = OperationMessage(text)
    }

    internal fun acknowledgeOperationMessage(message: OperationMessage) {
        mutableOperationMessage.compareAndSet(message, null)
    }

    internal fun submitConfigChange(change: (AppConfig) -> AppConfig) = changeConfig(change)

    internal fun setFindProcess(enabled: Boolean) = changeConfig(
        change = { it.copy(findProcess = enabled) },
        reloadRunningVpn = true,
    )

    private fun changeConfig(change: (AppConfig) -> AppConfig, reloadRunningVpn: Boolean = false) {
        operationScope.launch {
            try {
                withContext(Dispatchers.IO) { updateConfig(change) }
                if (reloadRunningVpn && VpnController.state.value is VpnState.Running) reloadVpn()
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                showOperationMessage(failure.message ?: appContext.getString(R.string.msg_config_save_failed))
            }
        }
    }

    private val mutableVpnConfig = MutableStateFlow<VpnConfig?>(null)
    private val listeners = CopyOnWriteArraySet<Listener>()
    private val daemonHandshakes = DaemonHandshakeCoordinator(
        scope = scope,
        currentDaemon = DaemonRegistry::daemon,
        canHandshake = { !isBlockedForNormal() },
        onAttachment = ::onDaemonChanged,
        onDisconnected = ::publishDisconnected,
        handshake = ::handshake,
    )
    private val daemonListener = DaemonRegistry.Listener(daemonHandshakes::attachmentChanged)
    private var hydrationJob: Job? = null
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

    /** Guards the single dehydrate request of this process. */
    private val dehydrateLock = Any()
    private var dehydrateRequested = false

    /**
     * Peer that received a completion request. A lost reply can be settled by a HYDRATED
     * observation from that peer.
     */
    @Volatile
    private var hydrateCompletionPeer: IDaemonService? = null

    /** The first startup handshake can reuse the catalogue registration from this hydration. */
    private val hydratedCataloguePeer = AtomicReference<IBinder?>()

    /**
     * The dehydrate request whose receipt is unknown after a failed call. A stable HYDRATED
     * observation from the same daemon settles it.
     */
    @Volatile
    private var unconfirmedDehydrate: UnconfirmedDehydrate? = null

    @Volatile
    private var stateLoaded = false

    private val devicePolicyUpdates = DevicePolicyUpdates {
        val state = snapshot.state
        state.config.toDevicePolicyUpdate(state.managedApps)
    }

    /** Guards every read-modify-write of [snapshot] and the publication that follows it. */
    private val publishLock = Any()

    /** Serializes the store write and its publication, so a snapshot never lags the state file. */
    private val stateLock = Any()

    /** Conflated wake-up for the hydration observer's read-only poll. */
    private val hydrationWake = Channel<Unit>(Channel.CONFLATED)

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

    internal val logs = LogRuntime(appContext, logBufferFile, daemonClient, scope) {
        if (isBlockedForNormal()) null else snapshot.state.config.logCollect
    }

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
                selfUpdates.recover()
                // A trial from an earlier process is settled on start or on the first daemon attach.
                displayOperations.recoverAttached()
                logs.resume()
            }
        }
    }

    /**
     * Blocks up to [timeoutMs] for the first state load to finish and returns whether it did.
     *
     * The persisted state loads asynchronously, so a reader that must act on a persisted field
     * (the Main bridge's attach reply carries `notHydrated`) waits through this instead of reading
     * the empty default snapshot. Returns immediately once [stateLoaded] is true.
     */
    fun awaitStateLoaded(timeoutMs: Long): Boolean {
        if (stateLoaded) return true
        if (timeoutMs <= 0L) return false
        try {
            runBlocking { withTimeoutOrNull(timeoutMs) { initialStateLoaded.await() } }
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        }
        return stateLoaded
    }

    internal suspend fun awaitInitialState() = initialStateLoaded.await()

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
        try {
            persistState(block)
        } catch (failure: RuntimeException) {
            reportError("保存状态失败：${failure.describe()}")
        }
    }

    /**
     * Persists a state change and publishes it, throwing when the store write fails.
     *
     * A caller that must not continue without the record (a self update) uses this instead of
     * [updateState], which only reports the failure. Blocking I/O.
     */
    internal fun persistState(block: (AppState) -> AppState): AppState =
        synchronized(stateLock) {
            val previous = snapshot.state
            val next = store.update(block)
            publish { it.copy(state = next) }
            if (next.managedApps != previous.managedApps || next.config != previous.config) {
                scope.launch { pushCurrentPolicy() }
            }
            next
        }

    /**
     * Persists a config change, publishes it and, when a daemon is attached, pushes the derived
     * policy through the attached session.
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
        pushCurrentPolicy()
        logs.configChanged()
        return next
    }

    /**
     * Runs one daemon method. A missing daemon or a daemon without that method becomes
     * [NEEDS_DAEMON], so the UI shows one readable message instead of an error code.
     */
    suspend fun <P, R> daemonCall(method: Method<P, R>, params: P): R =
        daemonCall(method, params, expectedDaemon = null)

    internal suspend fun <P, R> daemonCall(
        method: Method<P, R>,
        params: P,
        expectedDaemon: IDaemonService?,
    ): R {
        if (isBlockedForNormal()) {
            throw RpcException(ErrorCode.UNAVAILABLE, "tekit 已暂停")
        }
        if (!DaemonRegistry.isConnected()) {
            throw RpcException(ErrorCode.UNAVAILABLE, NEEDS_DAEMON)
        }
        try {
            return daemonClient.call(method, params, expectedDaemon = expectedDaemon)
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
            daemonCall(Methods.SystemStop, Unit, expectedDaemon = daemon)
        } catch (failure: RpcException) {
            publish(currentDaemon = daemon) { it.copy(lastError = "停止 daemon 失败：${failure.describe()}") }
            throw failure
        }
        daemonHandshakes.stopped(daemon)
    }

    /** Requests a retry when the current handshake has finished or is waiting to retry. */
    fun retryHandshake() {
        daemonHandshakes.refresh(DaemonRegistry.daemon(), force = false)
    }

    /** Re-runs negotiation for the attached peer or publishes a disconnected snapshot. */
    fun refresh() {
        daemonHandshakes.refresh(DaemonRegistry.daemon())
    }

    internal suspend fun readSprdStartup(): SprdStartupStatus? = try {
        daemonClient.call(Methods.SystemSprdStartup, Unit)
    } catch (failure: RpcException) {
        null
    }

    private fun publishDisconnected(daemon: IDaemonService?) {
        publish(currentDaemon = daemon) {
            it.copy(
                daemonConnected = false,
                daemonStatus = null,
                permissions = null,
                statusText = STATUS_DISCONNECTED,
            )
        }
    }

    fun startVpn() {
        if (isBlockedForNormal() || !DaemonRegistry.isConnected()) return
        scope.launch {
            if (isBlockedForNormal() || !DaemonRegistry.isConnected()) return@launch
            try {
                refreshVpnConfig()
                VpnController.start(appContext)
            } catch (failure: RuntimeException) {
                reportError("启动 VPN 失败：${failure.describe()}")
            }
        }
    }

    fun reloadVpn() {
        if (isBlockedForNormal()) return
        VpnController.reload(appContext)
    }

    /** Remembers the filter of the log page. */
    fun setLogFilter(filter: LogFilter) {
        persistState { it.copy(logFilter = filter) }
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
                val repaired = daemonClient.call(Methods.SystemRepair, Unit, expectedDaemon = daemon)
                val floating = readFloatingAvailability(daemon)
                publish(currentDaemon = daemon) {
                    it.copy(permissions = repaired, floating = floating, lastError = null)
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

    /** Starts a package workflow after checking App state under the suspension lock. */
    internal suspend fun <T> withPackageMutation(block: suspend () -> T): T = PackageOperations.withLock {
        if (isBlockedForNormal()) throw RpcException(ErrorCode.UNAVAILABLE, "tekit 已暂停")
        block()
    }

    /**
     * Persists the suspension intent and submits the App-owned package plan to the attached
     * daemon. A receipt acknowledges the transition and carries any failed cleanup items.
     */
    fun dehydrate() {
        dehydrate(expectedDaemon = null)
    }

    internal fun dehydrateFromActionKey(daemon: IDaemonService) {
        dehydrate(expectedDaemon = daemon)
    }

    internal fun dehydrateWhenIdle(eligible: () -> Boolean): Job? = dehydrate(expectedDaemon = null, eligible)

    private fun dehydrate(expectedDaemon: IDaemonService?, eligible: (() -> Boolean)? = null): Job? {
        if (isBlockedForNormal()) {
            if (eligible == null) reportError("tekit 已暂停，无法再次暂停")
            return null
        }
        synchronized(dehydrateLock) {
            if (dehydrateRequested) return null
            dehydrateRequested = true
        }
        return scope.launch {
            try {
                if (!PackageOperations.tryWithLock { dehydrateAttachedApp(expectedDaemon, eligible) } && eligible == null) {
                    reportError("有进行中的操作，无法暂停 tekit")
                }
            } finally {
                synchronized(dehydrateLock) { dehydrateRequested = false }
            }
        }
    }

    /** Takes and persists the package snapshot under the process-wide package lock. */
    private suspend fun dehydrateAttachedApp(expectedDaemon: IDaemonService?, eligible: (() -> Boolean)?) {
        if (isBlockedForNormal()) return
        if (snapshot.daemonStatus == null) {
            if (eligible == null) reportError("daemon 尚未完成握手，无法暂停 tekit")
            return
        }
        // Persist the suspension flag only when the peer can accept system.dehydrate.
        val daemon = expectedDaemon ?: DaemonRegistry.daemon()
        if (daemon == null) {
            if (eligible == null) reportError("daemon 当前无法开始暂停，请稍后重试")
            return
        }
        val capability = readHydrationStatus(daemon)
        if (capability?.state != HydrationState.HYDRATED) {
            if (eligible == null) reportError("daemon 当前无法开始暂停，请稍后重试")
            return
        }
        if (!isCurrent(daemon)) {
            return
        }
        val current = snapshot.state
        val pendingInstalls = PendingInstalls.snapshot()
        if (current.display.trial != null ||
            current.update.phase == UpdatePhase.INSTALLING ||
            current.update.phase == UpdatePhase.INSTALLED ||
            current.installClaims.isNotEmpty() ||
            pendingInstalls.isNotEmpty() ||
            ActivationController.isRunning()
        ) {
            if (eligible == null) reportError("有进行中的操作，无法暂停 tekit")
            return
        }
        val apps = lifecycleApps(current, pendingInstalls)
        if (eligible != null && !withContext(Dispatchers.Main.immediate) { eligible() }) return
        try {
            persistState { state -> state.copy(notHydrated = true) }
        } catch (failure: RuntimeException) {
            reportError("保存暂停状态失败：${failure.describe()}")
            return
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
            return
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
            return
        }
        unconfirmedDehydrate = UnconfirmedDehydrate(daemon)
        hydrationWake.trySend(Unit)
    }

    /** Stops every automatic App track before the daemon runs the dehydrate cleanup. */
    private suspend fun onNotHydratedEntered() {
        hydratedCataloguePeer.set(null)
        daemonHandshakes.cancel()
        selfUpdates.recover()
        hydrateCompletionPeer = null
        unconfirmedDehydrate = null
        logs.stop()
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
        if (hydrationJob?.isActive == true) {
            hydrationWake.trySend(Unit)
            return
        }
        hydrationJob = scope.launch { observeHydration() }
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
                HydrationState.APP_READY -> {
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
                        unresolved.daemon.asBinder() == daemon.asBinder()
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
                HydrationState.NOT_HYDRATED -> {
                    hydratedSince = null
                    hydrateCompletionPeer = null
                    unconfirmedDehydrate = null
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
            devicePolicyUpdates.withLatestPolicy { policy ->
                DaemonSession(daemonClient, daemon).pushPolicy(policy)
            }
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
        val binder = daemon.asBinder()
        val completedHydration = hydrateCompletionPeer?.asBinder() == binder
        if (completedHydration) hydratedCataloguePeer.set(binder)
        try {
            persistState { state -> state.copy(notHydrated = false) }
        } catch (failure: RuntimeException) {
            hydratedCataloguePeer.compareAndSet(binder, null)
            reportHydrationError("保存恢复状态失败：${failure.describe()}")
            return false
        }
        hydrateCompletionPeer = null
        unconfirmedDehydrate = null
        publish { it.copy(hydration = null, hydrationError = null) }
        hydrateResume()
        if (completedHydration) scope.launch { openDockAfterHydration(daemon) }
        return true
    }

    private suspend fun openDockAfterHydration(daemon: IDaemonService) {
        if (isBlockedForNormal()) return
        val component = ComponentName(appContext, DockActivity::class.java).flattenToString()
        try {
            daemonClient.call(Methods.SystemStartActivity, StartActivityParams(component), expectedDaemon = daemon)
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            Log.w(TAG, "could not open Dock after hydration: ${failure.describe()}", failure)
        }
    }

    /** Re-arms the ordinary startup tracks after a controlled clear of the blocked state. */
    private fun hydrateResume() {
        hydrationJob = null
        ensureRuntimeAfterBackgroundAttach()
        selfUpdates.recover()
        displayOperations.recoverAttached()
        logs.resume()
        refresh()
    }

    private fun reportHydrationError(message: String) {
        if (snapshot.hydrationError != message) Log.w(TAG, message)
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
        displayOperations.onDaemonChanged()
        if (isBlockedForNormal()) {
            onBlockedDaemonChanged(daemon)
            return
        }
        logs.onDaemonChanged(daemon != null)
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
        ensureRuntimeAfterBackgroundAttach()
        selfUpdates.recover()
    }

    /** Android 9 can restore Main's foreground service after a provider-only process start. */
    private fun ensureRuntimeAfterBackgroundAttach() {
        if (Build.VERSION.SDK_INT != Build.VERSION_CODES.P) return
        scope.launch(Dispatchers.Main.immediate) {
            if (!isBlockedForNormal() && DaemonRegistry.isConnected()) {
                RuntimeService.ensureStarted(appContext)
            }
        }
    }

    /**
     * The daemon attach/death while ordinary behaviour is blocked. It only keeps the read-only
     * hydration observation armed; no handshake, policy or normal session state is published.
     */
    private fun onBlockedDaemonChanged(daemon: IDaemonService?) {
        if (daemon == null && snapshot.hydration != null) {
            publish { it.copy(hydration = null) }
        }
        startHydrationObserver()
    }

    /** Negotiates and initializes one peer. A true result requests a readiness retry. */
    private suspend fun handshake(daemon: IDaemonService): Boolean {
        if (!isCurrentAndNormal(daemon)) return false
        val session = DaemonSession(daemonClient, daemon)
        val status = try {
            session.readStatus()
        } catch (failure: RpcException) {
            currentCoroutineContext().ensureActive()
            if (!isCurrentAndNormal(daemon)) return false
            publish(currentDaemon = daemon) {
                it.copy(
                    daemonConnected = true,
                    daemonStatus = null,
                    permissions = null,
                    statusText = STATUS_HANDSHAKE_FAILED,
                    lastError = "连接 daemon 失败：${failure.describe()}",
                )
            }
            return false
        }
        return runHandshakeSteps(session, status)
    }

    /** Applies App state and recovers pending operations for the peer that passed negotiation. */
    private suspend fun runHandshakeSteps(session: DaemonSession, status: DaemonStatus): Boolean {
        val daemon = session.daemon
        if (!isCurrentAndNormal(daemon)) return false
        var permissions: PermissionSnapshot? = null
        var failure: String? = null
        devicePolicyUpdates.withLatestPolicy { policy ->
            if (!isCurrentAndNormal(daemon)) return@withLatestPolicy
            try {
                session.pushPolicy(policy)
            } catch (error: RpcException) {
                if (error.code != ErrorCode.UNKNOWN_METHOD) {
                    failure = "推送策略失败：${error.describe()}"
                }
            }
            try {
                permissions = session.call(Methods.SystemPermissions, Unit)
            } catch (error: RpcException) {
                if (error.code != ErrorCode.UNKNOWN_METHOD) {
                    failure = "读取权限状态失败：${error.describe()}"
                }
            }
        }
        if (!isCurrentAndNormal(daemon)) return false
        var mdmNote: String? = null
        var reconciled = false
        try {
            mdmNote = CatalogueReconciliation.reconcile(this, session)
            reconciled = true
        } catch (error: RpcException) {
            failure = "结算 MDM 目录失败：${error.describe()}"
        }
        if (!isCurrentAndNormal(daemon)) return false
        try {
            val registeredByHydration = hydratedCataloguePeer.getAndSet(null) == daemon.asBinder()
            OwnedApps.ensure(this, expectedDaemon = daemon, includeSelf = !reconciled || !registeredByHydration)
        } catch (error: RpcException) {
            if (error.code != ErrorCode.UNKNOWN_METHOD) {
                failure = failure ?: "同步 MDM 自有行失败：${error.describe()}"
            }
        } catch (error: RuntimeException) {
            if (error is CancellationException) throw error
            failure = failure ?: "同步 MDM 自有行失败：${error.describe()}"
        }
        if (!isCurrentAndNormal(daemon)) return false
        val hydrationFailure = ensureHydrationComplete(session)
        currentCoroutineContext().ensureActive()
        if (!isCurrentAndNormal(daemon)) return false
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
            return true
        }
        val recoveryFailure = displayOperations.recover(daemon)
        val floating = readFloatingAvailability(daemon)
        currentCoroutineContext().ensureActive()
        if (!isCurrentAndNormal(daemon)) return false
        publish(currentDaemon = daemon) {
            it.copy(
                daemonConnected = true,
                daemonStatus = status,
                permissions = permissions,
                floating = floating,
                statusText = "daemon 已连接（${status.state}，pid ${status.pid}）",
                lastError = failure ?: recoveryFailure ?: mdmNote ?: status.lastError,
            )
        }
        return false
    }

    private suspend fun readFloatingAvailability(daemon: IDaemonService): FloatingAvailability? = try {
        daemonClient.call(Methods.DockFloatAvailability, Unit, expectedDaemon = daemon)
    } catch (_: RpcException) {
        null
    }

    /**
     * The App's attach reply already carries its hydration declaration, so the normal handshake
     * only waits for the daemon to reflect it. Returns a retriable message while the daemon
     * reports APP_READY, and "tekit 已暂停" while it reports NOT_HYDRATED, so the caller keeps
     * the UI out of the fully connected state and retries. Null means the daemon is HYDRATED.
     */
    private suspend fun ensureHydrationComplete(session: DaemonSession): String? {
        if (!isCurrentAndNormal(session.daemon)) return null
        val hydration = try {
            session.call(Methods.SystemHydration, Unit, HYDRATION_RPC_TIMEOUT_MS)
        } catch (failure: RpcException) {
            if (failure.code == ErrorCode.UNKNOWN_METHOD) return null
            return "读取 tekit 状态失败：${failure.describe()}"
        } catch (failure: RuntimeException) {
            if (failure is CancellationException) throw failure
            return "读取 tekit 状态失败：${failure.describe()}"
        }
        return when (hydration.state) {
            HydrationState.HYDRATED -> null
            HydrationState.APP_READY -> "等待 daemon 完成复水"
            HydrationState.NOT_HYDRATED -> "tekit 已暂停"
        }
    }

    /** Sends the latest saved policy to the attached peer. */
    private suspend fun pushCurrentPolicy() {
        devicePolicyUpdates.withLatestPolicy { policy ->
            if (isBlockedForNormal()) return@withLatestPolicy
            val daemon = DaemonRegistry.daemon() ?: return@withLatestPolicy
            try {
                DaemonSession(daemonClient, daemon).pushPolicy(policy)
            } catch (failure: RpcException) {
                if (!isCurrentAndNormal(daemon)) return@withLatestPolicy
                reportError(
                    when (failure.code) {
                        ErrorCode.UNKNOWN_METHOD, ErrorCode.UNAVAILABLE -> "策略未推送：$NEEDS_DAEMON"
                        else -> "推送策略失败：${failure.describe()}"
                    },
                )
            }
        }
    }

    private fun isCurrent(daemon: IDaemonService): Boolean =
        DaemonRegistry.daemon()?.asBinder() === daemon.asBinder()

    internal fun isCurrentAndNormal(daemon: IDaemonService): Boolean =
        !isBlockedForNormal() && isCurrent(daemon)

    internal fun requireDaemon() {
        if (isBlockedForNormal()) {
            throw RpcException(ErrorCode.UNAVAILABLE, "tekit 已暂停")
        }
        if (DaemonRegistry.daemon() == null) {
            throw RpcException(ErrorCode.UNAVAILABLE, "tekit-daemon is not connected")
        }
    }

    internal fun reportError(message: String?) {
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

    private fun observeVpnStops() {
        scope.launch {
            var previous = VpnController.state.value
            VpnController.state.collect { state ->
                if (!isBlockedForNormal() && previous.wasLive() && state is VpnState.Stopped) {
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
        private const val STATUS_HYDRATING = "tekit 正在恢复…"

        private const val HYDRATION_POLL_MS = 1_000L
        /** Outlasts the daemon's five-second exclusive gate wait. */
        private const val HYDRATION_SETTLE_MS = 6_000L
        private const val HYDRATION_RETRY_MS = 2_000L
        private const val HYDRATION_RPC_TIMEOUT_MS = 10_000L
    }
}

/** A daemon that rejects `system.hydrateApply` at its hydration gate accepts the two-step handshake. */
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
