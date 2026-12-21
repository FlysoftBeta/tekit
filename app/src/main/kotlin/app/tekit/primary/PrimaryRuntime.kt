package app.tekit.primary

import android.app.Application
import android.util.Log
import app.tekit.MainProcessRuntime
import app.tekit.ManagementAuthority
import app.tekit.RuntimeRole
import app.tekit.ipc.DaemonCommand
import app.tekit.ipc.DaemonRegistry.Attachment
import app.tekit.permissions.VpnPolicyRecovery
import app.tekit.permissions.attachedVpnPolicy
import app.tekit.primary.apps.MainUserApps
import app.tekit.primary.apps.PrimaryProfileInstall
import app.tekit.primary.mdm.PrimaryAppList
import app.tekit.primary.mdm.PrimaryCatalogue
import app.tekit.primary.update.SelfUpdate
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.ManagedProfileDeleteResult
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.StartActivityParams
import app.tekit.protocol.describe
import app.tekit.sharing.PrimaryStatusSharing
import app.tekit.state.AppConfig
import app.tekit.state.AppState
import app.tekit.state.AppStateStore
import app.tekit.state.DockOpenMode
import app.tekit.state.SharedPrimaryPreferences
import app.tekit.vpn.ProfileVpnPolicy
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnProcessMode
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal sealed interface ManagedProfileDeletionCompletion {
    data object Deleted : ManagedProfileDeletionCompletion

    data class Incomplete(val reply: ManagedProfileDeleteResult) : ManagedProfileDeletionCompletion {
        val unconfirmed = reply.failures.any { it.error.code == ErrorCode.TIMEOUT }
    }

    data class Failed(val failure: Exception) : ManagedProfileDeletionCompletion {
        val unconfirmed = failure is RpcException &&
            (failure.code.mayHaveExecuted || failure.code == ErrorCode.PROTOCOL)
    }
}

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
        log = { priority, message -> Log.println(priority, TAG, message) },
        reportError = { reportError(it) },
    )
    private val daemonSession: PrimaryDaemonSession = PrimaryDaemonSession(
        scope = scope,
        readPolicy = { state.toDevicePolicy() },
        onReady = { attachment ->
            companionSetup.onDaemonReady(attachment)
            companionSetup.refreshInstallation()
        },
    )
    val statusSharing = PrimaryStatusSharing(application) { sharedPrimaryPreferences }
    val profileConnection = statusSharing.profileConnection
    val companionSession = profileConnection.companionSession
    val companionSetup = PrimaryCompanionSetup(
        scope, record, daemonSession, companionSession, ::reportError,
        readSharing = statusSharing::view,
        lastSessionId = profileConnection::lastCompanionSessionId,
    )
    val display = PrimaryDisplay(scope, record, daemonSession, ::reportError)
    private val vpnPolicy = ProfileVpnPolicy(application)
    val vpn = PrimaryVpn(
        scope = scope,
        record = record,
        hasManagementAuthority = ManagementAuthority(application)::primaryAllowed,
        isPolicyReady = vpnPolicy::isReady,
        updateConfig = ::updateConfig,
        requestReload = { VpnController.reload(appContext) },
        reportError = { reportError(it) },
    )
    val mainUserApps = MainUserApps(record, daemonSession, ::refreshVpnConfig)
    val profileInstall = PrimaryProfileInstall(application, daemonSession)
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
        reportError = { reportError(it) },
    )

    /** True once the product record is loaded. */
    val configLoaded: Boolean get() = record.loaded

    val state: AppState get() = snapshot.state
    val sharedPrimaryPreferences: SharedPrimaryPreferences? get() = record.sharedPrimaryPreferences
    internal val daemonGeneration: Long? get() = daemonSession.readyAttachment()?.generation
    val daemonReady: Boolean get() = daemonSession.hasLiveReadyAttachment()
    val lastError: String? get() = snapshot.lastError

    val dockTaskSessions: Flow<PrimaryDockTasks?> get() = daemonSession.dockTaskSessions

    fun readyDockTasks(): PrimaryDockTasks? = daemonSession.readyDockTasks()

    override fun onManagementLost() {
        PrimaryVpnStartup.requestReconciliation()
        profileConnection.onManagementLost()
    }

    /** Loads the product record and starts configuration-dependent services after settlement. */
    fun start(onConfigured: () -> Unit) {
        VpnProcessMode.installCore(profileConnection, vpn::canRun)
        profileConnection.monitor()
        record.start {
            companionSetup.observeConnection()
            onConfigured()
            vpn.observeStops()
            selfUpdate.recover()
            observeDaemonSession()
            daemonSession.start()
            logs.start()
            PrimaryVpnStartup.start(
                application,
                vpn,
                VpnPolicyRecovery(
                    read = vpnPolicy::readiness,
                    readyDaemon = {
                        attachedVpnPolicy(
                            Methods.ProfileVpnPolicy, daemonSession.readyAttachment(), daemonSession::clientFor,
                        )
                    },
                    applyLocally = { enabled, stillCurrent ->
                        vpn.withIntent { current ->
                            if (current == enabled) {
                                if (enabled) vpnPolicy.enable(stillCurrent) else vpnPolicy.disable(stillCurrent)
                            }
                        }
                    },
                ),
            )
        }
    }

    /** Loads the record and settles installer preferences before displaying settings. */
    internal suspend fun prepareSettings(encoded: String?, installCompanion: Boolean): String? =
        withContext(Dispatchers.IO) { record.prepareSettings(encoded, installCompanion) }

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

    /** Dispatches an authorized Companion request if the saved record enables Home opening. */
    fun openDockFromCompanion(launchDock: () -> Unit): Boolean {
        if (record.loadedState?.homeDockEnabled != true) return false
        launchDock()
        return true
    }

    /** Requests a deliberate daemon stop on the current Primary session. */
    suspend fun stopDaemon() = daemonSession.stop(::reportError)

    /** A new handshake triggers the same installation readback when its attachment becomes ready. */
    fun refresh() {
        companionSetup.refreshInstallation()
        daemonSession.refresh()
    }

    /** Republishes the VPN configuration after the process-local pending install set changes. */
    private fun refreshVpnConfig() {
        synchronized(publishLock) {
            record.loadedState?.let(vpn::refreshConfig)
        }
    }

    /** Runs `system.repair`; returns false without starting when no daemon session exists. */
    fun repairPermissions(): Boolean {
        if (daemonSession.repairPermissions() != null) return true
        reportError("daemon 未就绪，无法修复权限")
        return false
    }

    /**
     * Opens [component] through the daemon, which calls Activity Manager as uid 1000 to start it
     * in the Managed Profile.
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
    suspend fun deleteManagedProfile(): ManagedProfileDeletionCompletion =
        try {
            val reply = daemonSession.requireReadyClient().call(Methods.ManagedProfileDelete, Unit, PROFILE_DELETE_TIMEOUT_MS)
            if (reply.failures.isEmpty()) {
                ManagedProfileDeletionCompletion.Deleted
            } else {
                ManagedProfileDeletionCompletion.Incomplete(reply)
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            ManagedProfileDeletionCompletion.Failed(failure)
        }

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
        private const val PROFILE_DELETE_TIMEOUT_MS = 60_000L
    }
}
