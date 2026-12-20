package app.tekit.primary

import android.app.Application
import android.util.Log
import app.tekit.MainProcessRuntime
import app.tekit.ManagementAuthority
import app.tekit.RuntimeRole
import app.tekit.dock.DockController
import app.tekit.dock.FloatingDock
import app.tekit.ipc.DaemonCommand
import app.tekit.ipc.DaemonRegistry.Attachment
import app.tekit.primary.apps.MainUserApps
import app.tekit.primary.mdm.PrimaryAppList
import app.tekit.primary.mdm.PrimaryCatalogue
import app.tekit.primary.update.SelfUpdate
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.ManagedProfileDeleteResult
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.StartActivityParams
import app.tekit.protocol.describe
import app.tekit.sharing.PrimaryProfileConnection
import app.tekit.sharing.PrimaryStatusSharing
import app.tekit.state.AppConfig
import app.tekit.state.AppState
import app.tekit.state.AppStateStore
import app.tekit.state.DockOpenMode
import app.tekit.state.InstallerAppConfig
import app.tekit.state.SharedPrimaryPreferences
import app.tekit.state.toSharedPrimaryPreferences
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnProcessMode
import java.io.File
import java.util.concurrent.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Assembles Primary services and publishes the product record and daemon session state.
 */
internal class PrimaryRuntime(private val application: Application) : MainProcessRuntime {
    override val role: RuntimeRole get() = RuntimeRole.PRIMARY

    private val appContext = application.createDeviceProtectedStorageContext()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Guards every read-modify-write of [snapshot] and the publication that follows it. */
    private val publishLock = Any()

    private val mutableSnapshot = MutableStateFlow(
        PrimarySnapshot(
            state = AppState(),
            daemonGeneration = null,
            daemonStatus = null,
            permissions = null,
            statusText = STATUS_DISCONNECTED,
            lastError = null,
        ),
    )
    val snapshotFlow: StateFlow<PrimarySnapshot> = mutableSnapshot.asStateFlow()
    val snapshot: PrimarySnapshot get() = snapshotFlow.value

    private val record = PrimaryState(
        store = AppStateStore(File(appContext.filesDir, AppStateStore.FILE_NAME)),
        scope = scope,
        readPublished = { snapshot.state },
        publish = ::publishState,
        clearLoadError = { error -> publish { if (it.lastError == error) it.copy(lastError = null) else it } },
        reportError = { reportError(it) },
    )
    private val daemonSession: PrimaryDaemonSession = PrimaryDaemonSession(
        scope = scope,
        readPolicy = { state.toDevicePolicy() },
        onReady = { attachment -> companionSetup.onDaemonReady(attachment) },
    )
    val statusSharing = PrimaryStatusSharing(application) { sharedPrimaryPreferences }
    val profileConnection = PrimaryProfileConnection(statusSharing)
    val companionSessionId: StateFlow<Long?> get() = profileConnection.companionSessionId
    val companionSetup = PrimaryCompanionSetup(scope, record, daemonSession, companionSessionId, ::reportError)
    val display = PrimaryDisplay(scope, record, daemonSession, ::reportError)
    val vpn = PrimaryVpn(
        scope = scope,
        record = record,
        updateConfig = ::updateConfig,
        requestReload = { VpnController.reload(appContext) },
        reportError = { reportError(it) },
    )
    val mainUserApps = MainUserApps(record, daemonSession, ::refreshVpnConfig)
    val catalogue = PrimaryCatalogue(record, daemonSession)
    val logs = PrimaryLogs(
        appContext = appContext,
        logBufferFile = File(DaemonCommand.LOG_BUFFER_PATH),
        scope = scope,
        daemonSession = daemonSession,
        record = record,
    )
    val appList = PrimaryAppList(record, daemonSession::requireReadyClient) { message, error ->
        publish { it.copy(lastAppListMessage = message, lastError = error) }
    }
    val selfUpdate = SelfUpdate(
        context = appContext,
        record = record,
        scope = scope,
        readyDaemonClient = daemonSession::requireReadyClient,
        publish = { message -> publish { it.copy(lastUpdateMessage = message) } },
        reportError = { reportError(it) },
    )

    /** True once the product record is loaded. */
    val configLoaded: Boolean get() = record.loaded

    val state: AppState get() = snapshot.state
    val sharedPrimaryPreferences: SharedPrimaryPreferences?
        get() = if (record.loaded) state.toSharedPrimaryPreferences() else null
    internal val daemonGeneration: Long? get() = daemonSession.readyAttachment()?.generation
    val daemonReady: Boolean get() = daemonGeneration != null
    val lastError: String? get() = snapshot.lastError

    /** Loads the product record and starts Dock. Configuration-dependent services wait for settlement. */
    override fun start() {
        VpnProcessMode.installCore(profileConnection, ManagementAuthority(application)::primaryAllowed)
        profileConnection.monitor()
        record.startWhenConfigured(snapshotFlow.map { it.state }) {
            companionSetup.observeConnection()
            FloatingDock.start(application, snapshotFlow.map { it.state })
            vpn.observeStops()
            selfUpdate.recover()
            observeDaemonSession()
            daemonSession.start()
            logs.start()
            PrimaryVpnStartup.start(application, vpn)
        }
        DockController.start(
            application = application,
            taskSessions = daemonSession.dockTaskSessions,
            readyTasks = daemonSession::readyDockTasks,
            allowBluetooth = snapshotFlow.map { it.state.config.allowBluetooth }.distinctUntilChanged(),
        )
    }

    /** Loads the record and processes the optional installer appConfig before displaying settings. */
    internal suspend fun prepareSettings(encoded: String?): String? =
        withContext(Dispatchers.IO) {
            record.awaitSettingsLoad()?.let { return@withContext it }
            val applied = try {
                record.settleInstallerConfig {
                    if (encoded.isNullOrEmpty()) return@settleInstallerConfig null
                    try {
                        InstallerAppConfig.decode(encoded)
                    } catch (_: IllegalArgumentException) {
                        Log.e(TAG, "invalid installer appConfig")
                        null
                    }
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: RuntimeException) {
                val message = "保存安装配置失败：${failure.describe()}"
                reportError(message)
                return@withContext message
            }
            if (applied) Log.i(TAG, "applied the installer appConfig")
            null
        }

    /** Persists and publishes the config, queuing any affected runtime work. */
    suspend fun updateConfig(block: (AppConfig) -> AppConfig): AppState =
        try {
            record.persistConfig(block)
        } catch (failure: RuntimeException) {
            val message = "保存配置失败：${failure.describe()}"
            reportError(message)
            throw IllegalStateException(message, failure)
        }

    /** Saves the selected Dock opening mode against the current installation record. */
    suspend fun setDockOpenMode(mode: DockOpenMode) {
        withContext(Dispatchers.IO) {
            record.awaitLoad()?.let { throw RpcException(ErrorCode.IO_ERROR, it) }
            record.persist {
                if (mode == DockOpenMode.HOME && !it.companionInstalled) {
                    throw RpcException(ErrorCode.UNAVAILABLE, "域外 Companion 尚未确认安装")
                }
                it.copy(dockOpenMode = mode)
            }
        }
    }

    /** Requests a deliberate daemon stop on the current Primary session. */
    suspend fun stopDaemon() = daemonSession.stop(::reportError)

    /** Runs a handshake or refreshes a ready daemon session. */
    fun refresh() {
        daemonSession.refresh()
    }

    /** Republishes the VPN configuration after the process-local pending install set changes. */
    private fun refreshVpnConfig() {
        synchronized(publishLock) {
            if (record.loaded) vpn.refreshConfig(state)
        }
    }

    /** Runs `system.repair`; returns false without starting when no daemon session exists. */
    fun repairPermissions(): Boolean {
        if (daemonSession.repairPermissions() != null) return true
        reportError("daemon 未就绪，无法修复权限")
        return false
    }

    /**
     * Opens [component] through the daemon, which starts it as uid 1000 with `am start -W`. A
     * process without an ActivityManager ProcessRecord cannot start an activity itself.
     *
     * A missing daemon or a daemon without `system.startActivity` becomes [NEEDS_DAEMON].
     */
    suspend fun startOemActivity(component: String) {
        try {
            daemonSession.client.call(Methods.SystemStartActivity, StartActivityParams(component))
        } catch (failure: RpcException) {
            if (failure.code == ErrorCode.UNAVAILABLE) {
                throw RpcException(failure.code, NEEDS_DAEMON, failure)
            }
            throw failure
        }
    }

    /** Asks the ready daemon to delete its Managed Profile. Android can stop Primary during deletion. */
    suspend fun deleteManagedProfile(): ManagedProfileDeleteResult =
        daemonSession.requireReadyClient().call(Methods.ManagedProfileDelete, Unit)

    private fun observeDaemonSession() {
        scope.launch {
            var previousReady: PrimaryDaemonSession.State.Ready? = null
            var previousAttachment: Attachment? = null
            daemonSession.state.collect {
                val session = synchronized(publishLock) {
                    val current = daemonSession.current
                    val ready = current as? PrimaryDaemonSession.State.Ready
                    val generation = ready?.session?.generation
                    val lastError = when {
                        current is PrimaryDaemonSession.State.Failed -> current.error
                        ready != null && ready.readback !== previousReady?.readback -> ready.readback.error
                        else -> snapshot.lastError
                    }
                    mutableSnapshot.value = snapshot.copy(
                        daemonGeneration = generation,
                        daemonStatus = ready?.status,
                        permissions = ready?.permissions,
                        statusText = current.statusText,
                        lastError = lastError,
                    )
                    current
                }
                val ready = session as? PrimaryDaemonSession.State.Ready
                if (ready?.session !== previousReady?.session) {
                    logs.onDaemonChanged()
                }
                previousReady = ready
                if (session.attachment !== previousAttachment) {
                    previousAttachment = session.attachment
                    if (previousAttachment != null) selfUpdate.recover()
                }
            }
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

    private fun reportError(message: String, attachment: Attachment? = null) {
        publish {
            if (attachment == null || daemonSession.readyAttachment() === attachment) {
                it.copy(lastError = message)
            } else {
                it
            }
        }
    }

    private fun publishState(state: AppState, initial: Boolean) {
        val changes = synchronized(publishLock) {
            val previous = snapshot.state
            // Publishing the settled snapshot can release the VPN startup watcher.
            vpn.onStatePublished(previous, state, initial)
            mutableSnapshot.value = snapshot.copy(state = state)
            primaryStateChanges(previous, state, initial)
        }
        if (changes.devicePolicy) scope.launch { pushCurrentPolicy() }
        if (changes.logCollection) scope.launch { logs.applyConfig() }
    }

    private fun publish(transform: (PrimarySnapshot) -> PrimarySnapshot) {
        synchronized(publishLock) {
            mutableSnapshot.value = transform(snapshot)
        }
    }

    companion object {
        private const val TAG = "PrimaryRuntime"
        private const val STATUS_DISCONNECTED = "daemon 未连接"
    }
}

/** Starts services once after loading and publishing a settled configuration. */
internal fun PrimaryState.startWhenConfigured(states: Flow<AppState>, onReady: () -> Unit) {
    start {
        states.first { !it.installerConfigPending }
        onReady()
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
