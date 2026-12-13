package app.tekit

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.UserManager
import android.util.Log
import androidx.core.content.ContextCompat
import app.tekit.bridge.IDaemonService
import app.tekit.logs.LogCollector
import app.tekit.logs.LogItem
import app.tekit.logs.LogKind
import app.tekit.logs.LogStore
import app.tekit.logs.LogText
import app.tekit.protocol.AppListChangeKey
import app.tekit.protocol.AppListPlan
import app.tekit.protocol.AppListSyncResult
import app.tekit.protocol.DaemonStatus
import app.tekit.protocol.DevicePolicy
import app.tekit.protocol.DisplayBaselineParams
import app.tekit.protocol.DisplayDensityParams
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.IflyLoginState
import app.tekit.protocol.MdmRow
import app.tekit.protocol.Method
import app.tekit.protocol.Methods
import app.tekit.protocol.PermissionSnapshot
import app.tekit.protocol.RpcException
import app.tekit.protocol.StartActivityParams
import app.tekit.protocol.TeardownParams
import app.tekit.protocol.TeardownResult
import app.tekit.protocol.TeardownStep
import app.tekit.protocol.UpdatePhase
import app.tekit.protocol.UpdateStatus
import app.tekit.protocol.describe
import app.tekit.state.AppConfig
import app.tekit.state.AppState
import app.tekit.state.AppStateStore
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The App-side owner of product state and of the daemon session.
 *
 * Only the main process constructs it. It loads `app-state.json` once, publishes an immutable
 * [Snapshot] after every change, and drives the session handshake whenever [DaemonRegistry] gains a
 * daemon: `system.hello`, `system.status`, the current policy, then `system.permissions`. The App
 * never calls `system.policy` without a live daemon session.
 *
 * Managed APK install and uninstall run through [installApk] and [uninstall]; their progress and
 * result are published as [Snapshot.lastInstallMessage].
 */
class ProductRuntime(
    private val store: AppStateStore,
    private val appContext: Context,
    private val logRoot: () -> File,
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
    )

    /** The App-owned log items and the live capture state shown by the log screen. */
    data class LogsState(
        val items: List<LogItem> = emptyList(),
        val collecting: Boolean = false,
        val lastError: String? = null,
    )

    fun interface Listener {
        fun onRuntimeChanged(snapshot: Snapshot)
    }

    /** The daemon RPC client; the dock reads recents, task control and snapshots through it too. */
    internal val daemonClient = DaemonClient()
    private val appListSync = AppListSync(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutableVpnConfig = MutableStateFlow<VpnConfig?>(null)
    private val mutableLogs = MutableStateFlow(LogsState())
    private val listeners = CopyOnWriteArraySet<Listener>()
    private val daemonListener = DaemonRegistry.Listener { daemon -> onDaemonChanged(daemon) }
    private var handshakeJob: Job? = null
    private var started = false

    @Volatile
    private var stateLoaded = false

    private var updateRecoveryAtAttach = false
    private var logsUnlocked = false
    private var unlockReceiver: BroadcastReceiver? = null
    private var logStore: LogStore? = null
    private var logCollector: LogCollector? = null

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

    /** The App-owned log items and capture state; the log screen collects this. */
    val logs: StateFlow<LogsState> = mutableLogs.asStateFlow()

    /** True after [start] loaded the persisted state and published the VPN config. */
    val configLoaded: Boolean get() = stateLoaded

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

    fun start() {
        if (started) return
        started = true
        var loadError: String? = null
        val loaded = try {
            store.load()
        } catch (failure: RuntimeException) {
            loadError = "读取 app-state.json 失败：${failure.describe()}"
            AppState()
        }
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
        stateLoaded = true
        recoverUpdate()
        DaemonRegistry.addListener(daemonListener)
        waitForLogStorage()
    }

    fun addListener(listener: Listener) {
        listeners.add(listener)
        listener.onRuntimeChanged(snapshot)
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
        pushPolicy(next.config.toDevicePolicy())
    }

    /**
     * Persists a state change and publishes it, throwing when the store write fails.
     *
     * A caller that must not continue without the record (a self update) uses this instead of
     * [updateState], which only reports the failure. Blocking I/O.
     */
    internal fun persistState(block: (AppState) -> AppState): AppState {
        val next = store.update(block)
        publish(snapshot.copy(state = next))
        return next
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
        val next = try {
            store.update { state -> state.copy(config = block(state.config)) }
        } catch (failure: RuntimeException) {
            val message = "保存配置失败：${failure.describe()}"
            reportError(message)
            throw IllegalStateException(message, failure)
        }
        publish(snapshot.copy(state = next))
        pushCurrentPolicy(next.config.toDevicePolicy())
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

    /** Stops tekit-daemon with `system.stop` and publishes the disconnected state. */
    suspend fun stopDaemon() {
        val daemon = DaemonRegistry.daemon()
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "daemon 未连接，无法停止")
        try {
            daemonCall(Methods.SystemStop, Unit)
        } catch (failure: RpcException) {
            reportError("停止 daemon 失败：${failure.describe()}")
            throw failure
        }
        if (isCurrent(daemon)) {
            handshakeJob?.cancel()
            handshakeJob = null
            publish(
                snapshot.copy(
                    daemonConnected = false,
                    daemonStatus = null,
                    permissions = null,
                    statusText = STATUS_DISCONNECTED,
                ),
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
     * Cancels an open density trial from a lifecycle callback without blocking it.
     *
     * Nothing is reported when the daemon is gone: it reverts its own trial when it exits, and the
     * Activity that owned the trial no longer exists.
     */
    fun cancelDisplayTrial() {
        if (!DaemonRegistry.isConnected()) return
        scope.launch {
            try {
                daemonClient.call(Methods.DisplayCancel, Unit)
            } catch (failure: RpcException) {
                Log.w(TAG, "could not cancel the display trial: ${failure.describe()}")
            }
        }
    }

    /** Re-runs the handshake; with no daemon it only re-publishes the disconnected state. */
    fun refresh() {
        val daemon = DaemonRegistry.daemon()
        if (daemon == null) {
            handshakeJob?.cancel()
            handshakeJob = null
            publish(
                snapshot.copy(
                    daemonConnected = false,
                    daemonStatus = null,
                    permissions = null,
                    statusText = STATUS_DISCONNECTED,
                ),
            )
            return
        }
        handshakeJob?.cancel()
        handshakeJob = scope.launch { handshake(daemon) }
    }

    /**
     * Starts the VPN. The published snapshot is refreshed first, so the service never reads the
     * config of an earlier state. The caller obtains the system consent dialog itself.
     */
    fun startVpn() {
        refreshVpnConfig()
        try {
            VpnController.start(appContext)
        } catch (failure: RuntimeException) {
            reportError("启动 VPN 失败：${failure.describe()}")
        }
    }

    fun stopVpn() {
        try {
            VpnController.stop(appContext)
        } catch (failure: RuntimeException) {
            reportError("停止 VPN 失败：${failure.describe()}")
        }
    }

    fun reloadVpn() {
        VpnController.reload(appContext)
    }

    /** Republish the item list and the collecting flag; no-op until credential storage is open. */
    fun refreshLogs() {
        if (!logsUnlocked) return
        scope.launch { refreshLogsNow() }
    }

    /** Saves one item now with the collector's lookback; throws while capture is not running. */
    suspend fun captureLogNow() {
        requireLogCollector().captureNow()
        refreshLogsNow()
        mutableLogs.update { it.copy(lastError = null) }
    }

    suspend fun deleteLog(id: String) {
        try {
            requireLogStore().delete(id)
        } finally {
            refreshLogsNow()
        }
    }

    /** Deletes every closed item; open windows are kept so the collector can finish them. */
    suspend fun clearLogs() {
        try {
            logStore?.clear(logCollector?.openIds().orEmpty())
        } finally {
            refreshLogsNow()
        }
    }

    /** The last [maxLines] lines of an item file, read on the IO dispatcher. */
    suspend fun readLog(
        id: String,
        kind: LogKind,
        maxLines: Int = LOG_VIEW_MAX_LINES,
    ): LogText =
        withContext(Dispatchers.IO) {
            requireLogStore().readLines(id, kind, maxLines)
        }

    private suspend fun refreshLogsNow() {
        if (!logsUnlocked) return
        val items =
            try {
                withContext(Dispatchers.IO) { requireLogStore().list() }
            } catch (failure: Exception) {
                mutableLogs.update { it.copy(lastError = "读取日志条目失败：${failure.describe()}") }
                return
            }
        mutableLogs.update {
            it.copy(items = items, collecting = logCollector?.isCollecting == true)
        }
    }

    /** Starts or stops capture for [config]; nothing starts before the credential storage is open. */
    private fun applyLogConfig(config: LogCollectConfig) {
        if (!logsUnlocked) return
        if (config.enabled) {
            requireLogCollector().start(config)
        } else {
            logCollector?.stop()
        }
        refreshLogs()
    }

    private fun requireLogStore(): LogStore =
        logStore ?: throw IllegalStateException("日志存储尚未就绪")

    private fun requireLogCollector(): LogCollector =
        logCollector ?: throw IllegalStateException("日志收集尚未就绪")

    /**
     * Logs live in credential-encrypted storage. The process is direct-boot aware, so wait for the
     * unlock broadcast instead of touching `files/logs` before the first unlock.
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

    private fun onLogStorageUnlocked() {
        if (logsUnlocked) return
        logsUnlocked = true
        val storage = LogStore(logRoot())
        logStore = storage
        // A previous process may have died with a window open; settle and expire before any capture.
        try {
            storage.closeAbandoned()
            storage.sweep(snapshot.state.config.logCollect.retentionDays, System.currentTimeMillis())
        } catch (failure: IOException) {
            Log.w(TAG, "could not settle old log items: ${failure.describe()}")
        }
        logCollector = LogCollector(
            store = storage,
            daemon = daemonClient,
            scope = scope,
            listener = object : LogCollector.Listener {
                override fun onCollectorChanged() {
                    refreshLogs()
                }

                override fun onCollectorError(message: String) {
                    mutableLogs.update { it.copy(lastError = message) }
                }
            },
        )
        refreshLogs()
        applyLogConfig(snapshot.state.config.logCollect)
    }

    /**
     * Republishes the snapshot for the current state. [PendingInstalls] changes between state
     * writes during an install, so the install path calls this after updating that set.
     */
    internal fun refreshVpnConfig() {
        publishVpnConfig(snapshot.state)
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
                if (isCurrent(daemon)) {
                    publish(snapshot.copy(permissions = repaired, lastError = null))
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
            publish(
                snapshot.copy(
                    lastError = null,
                    lastAppListMessage = "应用列表：${plan.synced} 条，待变更 ${plan.entries.size} 项",
                ),
            )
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
     * with the keep/scope sets of the current state. The result is published as
     * [Snapshot.lastAppListMessage] and a failure is rethrown for the UI.
     */
    suspend fun appListApply(
        plan: AppListPlan,
        selected: List<AppListChangeKey>,
    ): AppListSyncResult =
        try {
            val result = appListSync.apply(this, plan, selected)
            publish(
                snapshot.copy(
                    lastError = null,
                    lastAppListMessage =
                        "应用列表已更新：新增 ${result.inserted}、更新 ${result.updated}、" +
                            "删除 ${result.deleted}，目录共 ${result.rows} 行",
                ),
            )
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
     * Installs one APK through the daemon. The caller waits; progress and the result are published
     * as [Snapshot.lastInstallMessage] and a failure is rethrown for the UI.
     */
    suspend fun installApk(file: File): MdmRow {
        requireDaemon()
        setInstallMessage("正在安装 APK…")
        return try {
            val row = ManagedApps.install(appContext, this, file)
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
     * Replaces the App with [file] through `update.install`. The caller waits; the result is
     * published as [Snapshot.lastUpdateMessage] and a failure is rethrown for the UI.
     *
     * The persisted `update` record is written by [SelfUpdate] before the daemon call, so a process
     * death caused by the package replacement is recovered on the next start.
     */
    suspend fun updateSelf(file: File): UpdateStatus {
        requireDaemon()
        setUpdateMessage("正在安装更新…")
        return try {
            val status = SelfUpdate.install(appContext, this, file)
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
    suspend fun teardown(): TeardownResult {
        requireDaemon()
        logCollector?.stop()
        setTeardownMessage("正在卸载…")
        return try {
            val result = daemonCall(Methods.Teardown, TeardownRequest.params(snapshot.state))
            setTeardownMessage(teardownMessage(result))
            result
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            setTeardownMessage("卸载失败：${failure.describe()}")
            throw failure
        }
    }

    /**
     * Settles an update record left open by a previous process: only the installed version may
     * prove success, and a definite failure is recorded with a reason. Runs on start and on the
     * first daemon attach.
     */
    private fun recoverUpdate() {
        val settled =
            try {
                UpdateRecovery.settle(
                    current = snapshot.state.update,
                    installedVersionCode = SelfUpdate.installedVersionCode(appContext),
                    daemonConnected = DaemonRegistry.isConnected(),
                )
            } catch (failure: RuntimeException) {
                reportError("读取更新状态失败：${failure.describe()}")
                return
            } ?: return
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
            else -> Unit
        }
    }

    private fun onDaemonChanged(daemon: IDaemonService?) {
        handshakeJob?.cancel()
        handshakeJob = null
        if (logsUnlocked) logCollector?.onDaemonChanged(daemon != null)
        if (daemon == null) {
            val wasConnected = snapshot.daemonConnected
            publish(
                snapshot.copy(
                    daemonConnected = false,
                    daemonStatus = null,
                    permissions = null,
                    statusText = STATUS_DISCONNECTED,
                    lastError = if (wasConnected) null else snapshot.lastError,
                ),
            )
            return
        }
        if (!updateRecoveryAtAttach) {
            updateRecoveryAtAttach = true
            scope.launch { recoverUpdate() }
        }
        publish(
            snapshot.copy(
                daemonConnected = true,
                daemonStatus = null,
                permissions = null,
                statusText = STATUS_CONNECTING,
            ),
        )
        handshakeJob = scope.launch { handshake(daemon) }
    }

    /**
     * Runs the hello/status pair of the initial handshake. The daemon publishes its App session only
     * after `BridgeProvider.attach()` returns, so a handshake started from inside that provider call
     * can see PERMISSION_DENIED or UNAVAILABLE for a few milliseconds. Both methods are idempotent;
     * retry only those two codes, up to [MAX_HANDSHAKE_RETRIES] times, 200 ms apart.
     */
    private suspend fun handshakeStatus(): DaemonStatus {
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
                return daemonClient.call(Methods.SystemStatus, Unit)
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

    private suspend fun handshake(daemon: IDaemonService) {
        val status = try {
            handshakeStatus()
        } catch (failure: RpcException) {
            if (isCurrent(daemon)) {
                publish(
                    snapshot.copy(
                        daemonConnected = true,
                        daemonStatus = null,
                        permissions = null,
                        statusText = STATUS_HANDSHAKE_FAILED,
                        lastError = "连接 daemon 失败：${failure.describe()}",
                    ),
                )
            }
            return
        }
        var permissions: PermissionSnapshot? = null
        var failure: String? = null
        try {
            daemonClient.call(Methods.SystemPolicy, snapshot.state.config.toDevicePolicy())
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
        if (!isCurrent(daemon)) return
        publish(
            snapshot.copy(
                daemonConnected = true,
                daemonStatus = status,
                permissions = permissions,
                statusText = "daemon 已连接（${status.state}，pid ${status.pid}）",
                lastError = failure ?: status.lastError,
            ),
        )
    }

    private fun pushPolicy(policy: DevicePolicy) {
        val daemon = DaemonRegistry.daemon() ?: return
        scope.launch {
            try {
                daemonClient.call(Methods.SystemPolicy, policy)
            } catch (failure: RpcException) {
                if (failure.code != ErrorCode.UNKNOWN_METHOD && isCurrent(daemon)) {
                    reportError("推送策略失败：${failure.describe()}")
                }
            }
        }
    }

    /** Pushes [policy] before [updateConfig] returns; the config itself is already persisted. */
    private suspend fun pushCurrentPolicy(policy: DevicePolicy) {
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
        publish(snapshot.copy(lastInstallMessage = message))
    }

    private fun setUpdateMessage(message: String) {
        publish(snapshot.copy(lastUpdateMessage = message))
    }

    private fun setTeardownMessage(message: String) {
        publish(snapshot.copy(lastTeardownMessage = message))
    }

    /** Publishes one application-list failure as both the status message and the last error. */
    private fun failAppList(prefix: String, failure: Throwable) {
        val message = "$prefix：${failure.describe()}"
        publish(snapshot.copy(lastError = message, lastAppListMessage = message))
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

    private fun teardownMessage(result: TeardownResult): String =
        if (result.failures.isEmpty()) {
            "卸载请求已完成，tekit 即将被卸载"
        } else {
            "卸载未完成，${result.failures.size} 项失败；tekit 未被卸载"
        }

    private fun reportError(message: String) {
        publish(snapshot.copy(lastError = message))
    }

    private fun publishVpnConfig(state: AppState) {
        val config = vpnConfigOf(state, PendingInstalls.snapshot())
        mutableVpnConfig.value = config
        VpnStateSource.publish(config)
    }

    private fun publish(next: Snapshot) {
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

    companion object {
        /** One readable line for "there is no daemon that can serve this method". */
        const val NEEDS_DAEMON = "需要 daemon/暂不可用"

        private const val TAG = "ProductRuntime"
        private const val STATUS_DISCONNECTED = "daemon 未连接"
        private const val STATUS_CONNECTING = "正在连接 daemon…"
        private const val STATUS_HANDSHAKE_FAILED = "daemon 已连接（握手失败）"
        private const val MAX_HANDSHAKE_RETRIES = 3
        private const val HANDSHAKE_RETRY_DELAY_MS = 200L
        private const val LOG_VIEW_MAX_LINES = 20_000
    }
}

private fun ErrorCode.isAttachRace(): Boolean =
    this == ErrorCode.PERMISSION_DENIED || this == ErrorCode.UNAVAILABLE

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
