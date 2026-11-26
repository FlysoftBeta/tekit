package app.tekit.daemon.systemd

import app.tekit.protocol.RootdStatus
import app.tekit.protocol.RpcException
import app.tekit.protocol.SystemdStatus
import app.tekit.protocol.UpdateStatus
import app.tekit.daemon.common.DaemonEnv
import app.tekit.protocol.Endpoints
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** The teksystemd process: owns every subsystem and the App-facing method surface. */
internal class SystemdDaemon(
    private val scope: CoroutineScope,
    private val system: SystemContext,
    private val bootstrapMode: Boolean,
) {
    val rootd = RootdLink(scope)
    private val helpers = HelperClient(rootd)
    val mdm = MdmOperations(helpers, rootd)
    val store = BootstrapStore(rootd)
    private val sdk = MdmSdkClient(system)
    val bootstrap = Tekboot(scope, store, rootd, mdm, system, sdk)
    private val permissions = PermissionGuard(scope, system, rootd)
    val appList = AppListSync(store, mdm, rootd, system)
    val updater = Updater(scope, store, rootd, sdk)
    private val handlers = app.tekit.protocol.Handlers()
    private val bridge = AppBridge(scope, handlers)

    init {
        SystemdService(this).register(handlers)
    }

    fun start() {
        rootd.start()
        bridge.start()
        updater.start()
        bootstrap.start()
        permissions.start()
        scope.launch(Dispatchers.IO) {
            try {
                mdm.setAssistant()
            } catch (failure: RpcException) {
                // Visibility is re-applied on the next app start.
            }
        }
    }

    suspend fun status(): SystemdStatus = SystemdStatus(
        uid = DaemonEnv.uid,
        pid = DaemonEnv.pid,
        protocolVersion = Endpoints.PROTOCOL_VERSION,
        rootd = rootdStatus(),
        update = updater.currentStatus(),
    )

    suspend fun permissions() = permissions.snapshot()

    suspend fun repairPermissions() = permissions.repair()

    fun updateStatus(): UpdateStatus = updater.currentStatus()

    fun bootstrapMode(): Boolean = bootstrapMode

    private suspend fun rootdStatus(): RootdStatus? = withTimeoutOrNull(ROOTD_STATUS_TIMEOUT_MS) {
        rootd.withClient { client ->
            RootdStatus(
                pid = client.pid,
                uid = client.uid,
                helpers = client.listHelpers(),
            )
        }
    } ?: null

    private companion object {
        const val ROOTD_STATUS_TIMEOUT_MS = 2_000L
    }
}
