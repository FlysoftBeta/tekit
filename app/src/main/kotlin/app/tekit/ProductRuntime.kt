package app.tekit

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Environment
import android.os.UserManager
import android.util.Log
import androidx.core.content.ContextCompat
import app.tekit.bridge.IDaemonService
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
import app.tekit.protocol.DevicePolicy
import app.tekit.protocol.DisplayBaselineParams
import app.tekit.protocol.DisplayDensityParams
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.HelloResult
import app.tekit.protocol.IflyLoginState
import app.tekit.protocol.ManagedProfileDeleteResult
import app.tekit.protocol.MdmRow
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
import app.tekit.state.LogCollectConfig
import app.tekit.vpn.KernelReloadState
import app.tekit.vpn.VpnConfig
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnState
import app.tekit.vpn.VpnStateSource
import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean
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
 * The product-state work of one [RuntimeRole].
 *
 * The Companion publishes a runtime default state and registers the daemon listener so the
 * session bridges and activation tracks see attaches; it reads and writes no product file and
 * schedules no log or update track. Primary and Unsupported keep the product state file and its
 * tracks.
 */
internal object ProductRuntimeMode {
    /** Only the managed Primary App owns the product state file. */
    fun ownsProductState(role: RuntimeRole): Boolean = role == RuntimeRole.PRIMARY

    fun registersDaemonListener(role: RuntimeRole): Boolean =
        when (role) {
            RuntimeRole.PRIMARY, RuntimeRole.COMPANION, RuntimeRole.UNSUPPORTED -> true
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
        store.loadOrSeed(freshInstallState())

    fun shouldRequest(
        role: RuntimeRole,
        intent: CompanionSetupIntent,
        alreadyRequested: Boolean,
    ): Boolean =
        role == RuntimeRole.PRIMARY &&
            intent == CompanionSetupIntent.PENDING &&
            !alreadyRequested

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
     * uncertain reply leaves the intent unchanged, and a recorded removal is never overwritten.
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
    /** The record with the main Companion removal intent written. */
    fun removed(state: AppState): AppState =
        state.copy(companionSetupIntent = CompanionSetupIntent.REMOVED)

    /**
     * Persists the removal intent before the daemon call.
     *
     * The call result, an uncertain reply or a thrown failure never clears the intent, so a later
     * process does not create the main Companion again automatically. Only a fresh install or the
     * explicit setup retry changes it.
     */
    suspend fun <R> afterMarkingRemoved(
        markRemoved: suspend () -> Unit,
        call: suspend () -> R,
    ): R {
        markRemoved()
        return call()
    }
}

/**
 * The App-side owner of product state and of the daemon session.
 *
 * The app.tekit process constructs it. A [RuntimeRole.PRIMARY] loads `app-state.json` once,
 * publishes an immutable [Snapshot] after every change, and drives the session handshake whenever
 * [DaemonRegistry] gains a daemon: the handshake reads `system.hello` and `system.status`; a
 * Primary session also pushes the current DevicePolicy with `system.policy` and reads the
 * permission snapshot with `system.permissions` before publishing the session state, while a
 * [RuntimeRole.COMPANION] session publishes only its connection state. A fresh Primary install
 * seeds the record with [CompanionSetupIntent.PENDING] before the installer appConfig can write it.
 * A Primary session requests `companion.setup` once per process after a handshake with no policy or
 * permission failure while the recorded intent is PENDING; an empty failure list records DONE, and
 * a failed or uncertain reply keeps PENDING, publishes [Snapshot.lastError] and is not retried
 * automatically in that process. The Maintenance page can retry explicitly: it records PENDING
 * again, waits for an in-flight handshake and runs one handshake itself when that wait did not
 * request the setup. A Companion publishes a runtime default [AppState] and registers
 * the daemon listener without reading or writing a product file. Other policy, permission, MDM,
 * display and engineer-mode operations happen only through explicit UI actions on a live daemon
 * session.
 *
 * Managed APK install and uninstall run through [installPackage] and [uninstall]; their progress and
 * result are published as [Snapshot.lastInstallMessage].
 */
class ProductRuntime(
    private val store: AppStateStore,
    private val appContext: Context,
    private val logBufferFile: File,
    val role: RuntimeRole,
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
        val lastCompanionRemoveMessage: String? = null,
        val lastManagedProfileDeleteMessage: String? = null,
        val lastAppListMessage: String? = null,
    )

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

    /** The hello/status pair of one handshake, taken before the version decision. */
    private data class HandshakeReply(val hello: HelloResult, val status: DaemonStatus)

    /** The daemon RPC client; the dock reads recents, task control and snapshots through it too. */
    internal val daemonClient = DaemonClient()
    private val appListSync = AppListSync()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutableVpnConfig = MutableStateFlow<VpnConfig?>(null)
    private val mutableLogs = MutableStateFlow(LogsState())
    private val listeners = CopyOnWriteArraySet<Listener>()
    private val daemonListener = DaemonRegistry.Listener { daemon -> onDaemonChanged(daemon) }
    private var handshakeJob: Job? = null
    private var updateSettleJob: Job? = null
    private var started = false

    /**
     * Whether this process already requested `companion.setup`. Process-local so a failed request
     * is not retried automatically in the same process; the recorded [CompanionSetupIntent] is the
     * cross-process fact, and the explicit retry clears this flag.
     */
    private val companionSetupRequested = AtomicBoolean(false)

    /** The running setup request, if any; the explicit retry does not start a second one. */
    @Volatile
    private var companionSetupJob: Job? = null

    /** Whether this role owns `app-state.json` and its background product tracks. */
    private val ownsProductState = ProductRuntimeMode.ownsProductState(role)

    /**
     * Whether the Primary found `app-state.json` when [start] began. It gates only the installer
     * appConfig: a missing record is a fresh install whose appConfig applies, while an existing
     * record is the user's state. The setup trigger reads the recorded intent. The Companion has no
     * product file and keeps this false.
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

    /**
     * The Primary's VPN intent, changed only by the Network page's master switch. The core startup
     * watch reads it from its own thread; the persisted copy is [AppState.vpnWanted]. The Companion
     * follows the primary user's always-on VPN setting instead of this value.
     */
    @Volatile
    internal var vpnWanted: Boolean = true
        private set

    /** Serializes the policy writes that follow the switch, so the last user intent wins. */
    private val vpnPolicyLock = Mutex()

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

    /** True after [start] published the initial state and the VPN config. */
    val configLoaded: Boolean get() = stateLoaded

    val state: AppState get() = snapshot.state
    val currentState: AppState get() = snapshot.state
    val daemonConnected: Boolean get() = snapshot.daemonConnected
    val daemonStatus: DaemonStatus? get() = snapshot.daemonStatus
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

    /**
     * Publishes the initial state and arms the daemon and log tracks.
     *
     * The Application calls this from `onCreate`. The Primary loads the persisted state and the log
     * storage off the main thread and registers the daemon listener after the load; the Companion
     * publishes the runtime default state and registers the listener directly. [configLoaded] turns
     * true only after the initial snapshot is published.
     */
    fun start() {
        if (started) return
        started = true
        if (!ownsProductState) {
            startCompanion()
            return
        }
        // Captured before the first load or write: a missing record is a fresh install, whatever
        // the loaded defaults look like.
        stateExistedAtStart = store.exists()
        scope.launch {
            var loadError: String? = null
            val loaded: AppState = try {
                // A missing record is seeded PENDING here, before this task publishes the initial
                // state that [applyInstallerConfig] waits for before writing its config.
                CompanionSetupTrigger.loadOrSeedFreshInstall(store)
            } catch (failure: RuntimeException) {
                loadError = "读取或初始化 app-state.json 失败：${failure.describe()}"
                AppState()
            }
            vpnWanted = loaded.vpnWanted
            try {
                synchronized(publishLock) {
                    snapshot = Snapshot(
                        state = loaded,
                        daemonConnected = false,
                        daemonStatus = null,
                        permissions = null,
                        statusText = STATUS_DISCONNECTED,
                        lastError = loadError,
                    )
                    mutableSnapshot.value = snapshot
                    publishVpnConfig(loaded)
                }
                stateLoaded = true
            } finally {
                // Also reached on a failed publication, so a waiting [applyInstallerConfig] never
                // blocks the Activity forever.
                initialStateLoaded.complete(Unit)
            }
            observeVpnStops()
            DaemonRegistry.addListener(daemonListener)
            recoverUpdate()
            waitForLogStorage()
        }
    }

    /**
     * Publishes the Companion's runtime default state and registers the daemon listener. No product
     * file, log storage or update recovery is touched.
     */
    private fun startCompanion() {
        synchronized(publishLock) {
            snapshot = Snapshot(
                state = AppState(),
                daemonConnected = false,
                daemonStatus = null,
                permissions = null,
                statusText = STATUS_DISCONNECTED,
                lastError = null,
            )
            mutableSnapshot.value = snapshot
            publishVpnConfig(snapshot.state)
        }
        stateLoaded = true
        initialStateLoaded.complete(Unit)
        if (ProductRuntimeMode.registersDaemonListener(role)) {
            DaemonRegistry.addListener(daemonListener)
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
     * never fails. The Primary writes the resulting state to `app-state.json`; the Companion updates
     * only its runtime state. Blocking I/O: it waits for the initial state publication.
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

    /**
     * Applies a state change, publishes it and pushes the derived policy to a live daemon. The
     * Primary writes the product file; the Companion keeps the change in its runtime state. Blocking
     * I/O on the Primary.
     */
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
     * Applies a state change and publishes it, throwing when the Primary's store write fails.
     *
     * A caller that must not continue without the record (a self update) uses this instead of
     * [updateState], which only reports the failure. The Companion applies the change to its
     * runtime state without a file. Blocking I/O on the Primary.
     */
    internal fun persistState(block: (AppState) -> AppState): AppState =
        synchronized(stateLock) {
            val next = if (ownsProductState) {
                store.update(block)
            } else {
                block(snapshot.state)
            }
            publish { it.copy(state = next) }
            next
        }

    /**
     * Applies a config change, publishes it and, when the Primary has an attached daemon, pushes
     * the derived [DevicePolicy] with `system.policy`.
     *
     * The Primary persists the config whether or not a daemon is connected; the next handshake
     * pushes it. The Companion applies the change to its runtime state without a file and pushes
     * nothing. A daemon that does not know `system.policy` reports [NEEDS_DAEMON] instead of
     * failing the change. The write is blocking I/O on the Primary, so callers run this off the
     * main thread.
     */
    suspend fun updateConfig(block: (AppConfig) -> AppConfig): AppState {
        val next = try {
            persistState { state -> state.copy(config = block(state.config)) }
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
     * Stops tekit-daemon with `system.stop` and publishes the disconnected state. The daemon writes
     * the deliberate-stop suppression; the main-user Companion owns activation attempts.
     */
    suspend fun stopDaemon() {
        val daemon = DaemonRegistry.daemon()
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "daemon 未连接，无法停止")
        try {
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
    fun cancelDisplayTrial() {
        if (!DaemonRegistry.isConnected()) return
        scope.launch {
            try {
                daemonClient.call(Methods.DisplayCancel, Unit)
            } catch (failure: RpcException) {
                Log.w(TAG, "could not cancel the display trial: ${failure.describe()}")
                return@launch
            }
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

    /**
     * Repeats the handshake for a user who asks to connect while a daemon is attached but not
     * usable; a handshake that is still running is left alone.
     */
    fun retryHandshake() {
        if (handshakeJob?.isActive != true) refresh()
    }

    /** Re-runs the handshake; with no daemon it only re-publishes the disconnected state. */
    fun refresh() {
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
     * Turns the Primary's VPN intent on, pushes the enabled policy and starts the service. The
     * caller obtains the system consent dialog itself; the core startup watch keeps the service up
     * from here. A Companion has no local VPN switch and returns without doing anything.
     */
    fun startVpn() {
        if (role != RuntimeRole.PRIMARY) return
        if (!DaemonRegistry.isConnected()) {
            reportError("daemon 未连接，无法启动 VPN")
            return
        }
        scope.launch {
            vpnPolicyLock.withLock {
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
     * Turns the Primary's VPN intent off: push the off policy, run the one-shot `vpn.restore` op,
     * and stop the service only when it reports no failed item. The op needs a live daemon; this
     * method refuses without one, and a failed op restores the enabled policy so the switch stays
     * on. A Companion has no local VPN switch and returns without doing anything.
     */
    fun disableVpn() {
        if (role != RuntimeRole.PRIMARY) return
        if (!DaemonRegistry.isConnected()) {
            reportError("daemon 未连接，无法关闭 VPN")
            return
        }
        scope.launch {
            vpnPolicyLock.withLock {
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
                            it.error.message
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

    /**
     * Best-effort re-enable after a failed disable; the ensure pass re-asserts the gates. Only the
     * Primary owns this intent.
     */
    private suspend fun restoreEnabledPolicy() {
        if (role != RuntimeRole.PRIMARY) return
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
        try {
            VpnController.stop(appContext)
        } catch (failure: RuntimeException) {
            reportError("停止 VPN 失败：${failure.describe()}")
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

    /** Starts or stops capture for [config]; nothing starts before the log buffer is open. */
    private fun applyLogConfig(config: LogCollectConfig) {
        openLogs?.collector?.start(config)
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
        applyLogConfig(snapshot.state.config.logCollect)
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
        val daemon = DaemonRegistry.daemon() ?: run {
            reportError("daemon 未连接，无法修复权限")
            return false
        }
        scope.launch {
            try {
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
        requireDaemon()
        setUpdateMessage("正在安装主侧与当前 App 的更新…")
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
            if (failure.code.mayHaveExecuted) {
                recoverUpdate()
            }
            throw failure
        } catch (failure: Exception) {
            setUpdateMessage("更新失败：${failure.describe()}")
            throw failure
        }
    }

    /**
     * Removes the main-user Companion through `companion.remove` and returns the daemon's failure
     * list. The intent is recorded as [CompanionSetupIntent.REMOVED] before the call and stays
     * REMOVED for every outcome, so a later process does not create the main Companion
     * automatically; the user retries the removal or the explicit setup retry from the Maintenance
     * page. The managed profile is left untouched; the result is published as
     * [Snapshot.lastCompanionRemoveMessage] and a failure is rethrown for the UI.
     */
    suspend fun removeCompanion(): CompanionRemoveResult {
        requireDaemon()
        setCompanionRemoveMessage("正在移除主侧 Companion…")
        return try {
            val result = CompanionRemoval.afterMarkingRemoved(
                markRemoved = { persistState { CompanionRemoval.removed(it) } },
                call = { daemonCall(Methods.CompanionRemove, Unit) },
            )
            setCompanionRemoveMessage(companionRemoveMessage(result))
            result
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            setCompanionRemoveMessage("移除主侧 Companion 失败：${failure.describe()}")
            throw failure
        }
    }

    /**
     * Explicitly records [CompanionSetupIntent.PENDING] and drives the setup through a handshake.
     * The Maintenance page uses this to retry an incomplete setup, restore a removed main
     * Companion, or repair a done placement removed outside the product.
     *
     * After the record and the process one-shot are reset, an active handshake is awaited; when it
     * did not request the setup, one handshake runs. The setup is requested only by the handshake's
     * successful `system.policy` push and `system.permissions` read, never directly here. Returns
     * true only when the setup was requested. A missing daemon, a setup already in flight, a state
     * write failure or a failed handshake/policy/permission step returns false and publishes
     * [Snapshot.lastError].
     */
    suspend fun retryCompanionSetup(): Boolean {
        if (role != RuntimeRole.PRIMARY) return false
        if (DaemonRegistry.daemon() == null) {
            reportError("daemon 未连接，无法重试主侧 Companion 设置")
            return false
        }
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
        companionSetupRequested.set(false)
        handshakeJob?.takeIf { it.isActive }?.join()
        if (CompanionSetupTrigger.retryNeedsHandshake(companionSetupRequested.get())) {
            val daemon = DaemonRegistry.daemon()
            if (daemon == null) {
                reportError("daemon 未连接，无法重试主侧 Companion 设置")
                return false
            }
            handshake(daemon)
        }
        return companionSetupRequested.get()
    }

    /**
     * Deletes the current managed profile through `managedProfile.delete` and returns the daemon's
     * failure list. The managed Primary, its settings and data go with the profile; the daemon
     * removes this App's profile after a successful reply, so the process may die afterwards.
     * Progress and the result are published as [Snapshot.lastManagedProfileDeleteMessage].
     */
    suspend fun deleteManagedProfile(): ManagedProfileDeleteResult {
        requireDaemon()
        openLogs?.collector?.stop()
        setManagedProfileDeleteMessage("正在删除 managed profile…")
        return try {
            val result = daemonCall(Methods.ManagedProfileDelete, Unit)
            setManagedProfileDeleteMessage(managedProfileDeleteMessage(result))
            result
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            setManagedProfileDeleteMessage("删除 managed profile 失败：${failure.describe()}")
            throw failure
        }
    }

    /**
     * Settles an update record left open by a previous process.
     *
     * Only the installed managed App version proves a completed installation update; an
     * `INSTALLING` record stays open for [UpdateRecovery.SETTLE_GRACE_MS], which covers the
     * daemon's install budget for the main Companion and the managed App, so a daemon that is
     * still installing is never reported as failed. The check runs after the state load, on every
     * daemon attach and once the grace deadline passes; a success that lands later still turns a
     * premature `FAILED` back into `COMPLETE`.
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

    private fun onDaemonChanged(daemon: IDaemonService?) {
        openLogs?.collector?.onDaemonChanged(daemon != null)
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
        if (ownsProductState) {
            scope.launch { recoverUpdate() }
        }
        handshakeJob = scope.launch { handshake(daemon) }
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
     * Runs one daemon handshake. A build mismatch is reported with its status; a matching build
     * publishes the connected session state.
     */
    private suspend fun handshake(daemon: IDaemonService) {
        val reply = try {
            handshakeReply()
        } catch (failure: RpcException) {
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
        when (DaemonVersionCheck.relation(reply.hello.daemonVersionCode)) {
            DaemonVersionRelation.DAEMON_NEWER ->
                publishVersionMismatch(
                    daemon,
                    reply.status,
                    "daemon 版本 ${reply.hello.daemonVersionCode} 高于 App 版本 " +
                        "${DaemonVersionCheck.appCode}；版本回退不受支持",
                )
            DaemonVersionRelation.DAEMON_OLDER ->
                publishVersionMismatch(
                    daemon,
                    reply.status,
                    "daemon 版本 ${reply.hello.daemonVersionCode} 低于 App 版本 " +
                        "${DaemonVersionCheck.appCode}；请重新安装 tekit",
                )
            DaemonVersionRelation.MATCH -> runHandshakeSteps(daemon, reply.status)
        }
    }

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
     * Publishes the connected state for a handshake with a matching daemon build.
     *
     * A Primary session pushes the current DevicePolicy and reads the permission snapshot first,
     * under [vpnPolicyLock] so the handshake and an explicit policy write keep the user's last
     * intent. A daemon that does not implement either method stays connected. The Companion session
     * publishes only its connection state.
     */
    private suspend fun runHandshakeSteps(daemon: IDaemonService, status: DaemonStatus) {
        if (!HandshakeSteps.pushesPolicyAndPermissions(role)) {
            publish(currentDaemon = daemon) {
                it.copy(
                    daemonConnected = true,
                    daemonStatus = status,
                    permissions = null,
                    statusText = "daemon 已连接（${status.state}，pid ${status.pid}）",
                    lastError = status.lastError,
                )
            }
            return
        }
        var permissions: PermissionSnapshot? = null
        var failure: String? = null
        vpnPolicyLock.withLock {
            if (!isCurrent(daemon)) return@withLock
            try {
                daemonClient.call(
                    Methods.SystemPolicy,
                    snapshot.state.config.toDevicePolicy(vpnEnabled = vpnWanted),
                )
            } catch (error: RpcException) {
                HandshakeSteps.failureMessage(error, "推送策略失败")?.let { failure = it }
            }
            if (!isCurrent(daemon)) return@withLock
            try {
                permissions = daemonClient.call(Methods.SystemPermissions, Unit)
            } catch (error: RpcException) {
                HandshakeSteps.failureMessage(error, "读取权限状态失败")?.let { failure = it }
            }
        }
        if (!isCurrent(daemon)) return
        publish(currentDaemon = daemon) {
            it.copy(
                daemonConnected = true,
                daemonStatus = status,
                permissions = permissions,
                statusText = "daemon 已连接（${status.state}，pid ${status.pid}）",
                lastError = failure ?: status.lastError,
            )
        }
        if (failure == null) requestCompanionSetup(daemon)
    }

    /**
     * Starts the one-shot `companion.setup` after the handshake published the connected state with
     * `system.policy` pushed and the permissions read.
     *
     * The request needs a Primary session, the recorded intent [CompanionSetupIntent.PENDING] and no
     * request made yet in this process. A handshake whose policy push or permission read reported a
     * failure does not request the setup, so the daemon never starts the main side without the
     * Primary's policy; a later successful handshake can still request it. The call runs on [scope]
     * so neither the handshake nor the UI waits for the long daemon operation. A failure publishes
     * [Snapshot.lastError] and the log and is not retried automatically in this process.
     */
    private fun requestCompanionSetup(daemon: IDaemonService) {
        if (!isCurrent(daemon)) return
        if (companionSetupJob?.isActive == true) return
        if (
            !CompanionSetupTrigger.shouldRequest(
                role = role,
                intent = snapshot.state.companionSetupIntent,
                alreadyRequested = companionSetupRequested.get(),
            )
        ) {
            return
        }
        if (!companionSetupRequested.compareAndSet(false, true)) return
        companionSetupJob = scope.launch { runCompanionSetup() }
    }

    /** Runs `companion.setup` with no parameters and publishes its failure information. */
    private suspend fun runCompanionSetup() {
        val result = try {
            daemonClient.call(
                Methods.CompanionSetup,
                Unit,
                COMPANION_SETUP_TIMEOUT_MS,
            )
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: RpcException) {
            Log.w(TAG, "companion setup failed: ${failure.describe()}")
            reportError("主侧 Companion 设置失败：${failure.describe()}")
            return
        } catch (failure: RuntimeException) {
            Log.w(TAG, "companion setup failed: ${failure.describe()}", failure)
            reportError("主侧 Companion 设置失败：${failure.describe()}")
            return
        }
        val message = CompanionSetupTrigger.resultMessage(result)
        if (message == null) {
            Log.i(TAG, "companion setup completed")
            recordCompanionSetupDone(result)
        } else {
            Log.w(TAG, "companion setup incomplete: $message")
            reportError(message)
        }
    }

    /** Records DONE when the intent is still PENDING; a recorded removal is left untouched. */
    private fun recordCompanionSetupDone(result: CompanionSetupResult) {
        val current = snapshot.state.companionSetupIntent
        if (CompanionSetupTrigger.afterResult(current, result) != CompanionSetupIntent.DONE) {
            return
        }
        try {
            persistState { state -> CompanionSetupTrigger.afterResult(state, result) }
        } catch (failure: RuntimeException) {
            reportError("保存状态失败：${failure.describe()}")
        }
    }

    /**
     * Pushes the Primary's current VPN intent with [config] off the main thread, serialized with
     * the switch. The Companion follows the primary user's always-on VPN and pushes no policy.
     */
    private fun pushCurrentPolicySoon(config: AppConfig) {
        if (role != RuntimeRole.PRIMARY) return
        scope.launch {
            vpnPolicyLock.withLock {
                pushCurrentPolicy(config.toDevicePolicy(vpnEnabled = vpnWanted))
            }
        }
    }

    /** Pushes [policy] before [updateConfig] returns; the config itself is already persisted. */
    private suspend fun pushCurrentPolicy(policy: DevicePolicy) {
        if (role != RuntimeRole.PRIMARY) return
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

    private fun requireDaemon() {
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
        if (result.failures.isEmpty()) {
            "主侧 Companion 移除请求已完成"
        } else {
            "主侧 Companion 移除未完成，${result.failures.size} 项失败"
        }

    private fun managedProfileDeleteMessage(result: ManagedProfileDeleteResult): String =
        if (result.failures.isEmpty()) {
            "managed profile 删除请求已完成，profile 即将被删除"
        } else {
            "managed profile 删除未完成，${result.failures.size} 项失败"
        }

    private fun reportError(message: String) {
        publish { it.copy(lastError = message) }
    }

    private fun publishVpnConfig(state: AppState) {
        val config = vpnConfigOf(state, PendingInstalls.snapshot())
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
     * Reports a VPN that the system or another app revoked. The Primary's intent stays on: its core
     * startup watch keeps retrying while the ensurer maintains the VPN gates. The Companion follows
     * the primary user's always-on VPN and has no service state of its own to report here.
     */
    private fun observeVpnStops() {
        if (role != RuntimeRole.PRIMARY) return
        scope.launch {
            var previous = VpnController.state.value
            VpnController.state.collect { state ->
                if (vpnWanted && previous.wasLive() && state is VpnState.Stopped) {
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
        private const val STATUS_VERSION_MISMATCH = "daemon 版本不匹配"
        private const val MAX_HANDSHAKE_RETRIES = 3
        private const val HANDSHAKE_RETRY_DELAY_MS = 200L

        /** Covers the daemon's main Companion install and its post-install ensure pass. */
        private const val COMPANION_SETUP_TIMEOUT_MS = 600_000L
        private const val BYTES_PER_MEGABYTE = 1024L * 1024
        private const val LOGS_REFRESH_INTERVAL_MS = 250L

        /** The unlock broadcast may precede the mount of shared storage by a few seconds. */
        private const val STORAGE_MOUNT_TIMEOUT_MS = 30_000L
        private const val STORAGE_MOUNT_POLL_MS = 200L
    }
}

private fun ErrorCode.isAttachRace(): Boolean =
    this == ErrorCode.PERMISSION_DENIED || this == ErrorCode.UNAVAILABLE
