package app.tekit.daemon.core

import android.util.Log
import app.tekit.daemon.common.DaemonEnv
import app.tekit.protocol.DeployStatus
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Handlers
import app.tekit.protocol.RootdStatus
import app.tekit.protocol.RpcException
import app.tekit.protocol.SystemdStatus
import app.tekit.protocol.describe
import kotlin.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Everything both teksystemd entrypoints share: the rootd link, the MDM helpers, the deployment
 * store, the permission guard, the application list sync, the updater and the App bridge. tekboot
 * builds the same runtime and only adds the deployment state machine on top of it.
 */
internal class SystemdRuntime(
    private val scope: CoroutineScope,
    val system: SystemContext,
    val lifecycle: SystemdLifecycle,
) {
    val rootd = RootdLink(scope)
    private val files = StateFiles()
    private val helpers = HelperClient(rootd)
    val ownedApps = OwnedAppStore(helpers)
    val deploy = DeployStore(files)
    val permissions = PermissionGuard(scope, system)
    val appList = AppListSync(rootd, ownedApps, system)
    val installer = OemInstaller(system)
    val display = DisplayDensity(scope)
    val updater = Updater(scope, files, rootd, system, installer, ownedApps, display, lifecycle)
    val teardown = Teardown(system, permissions, ownedApps, display, rootd, updater, lifecycle)
    private val handlers = Handlers { method, failure ->
        Log.e(TAG, "unexpected failure in $method", failure)
    }
    private val bridge = AppBridge(scope, handlers)

    init {
        SystemdService(this).register(handlers)
        lifecycle.onHandover(
            SystemdLifecycle.HandoverHooks(
                prepare = {
                    permissions.stop()
                    rootd.suspendLink()
                },
                recover = {
                    rootd.resumeLink()
                    bridge.reattach()
                    permissions.start()
                },
            ),
        )
        lifecycle.onExit("permission guard") { permissions.stop() }
        lifecycle.onExit("display density trial") { display.cancel() }
        lifecycle.onExit("update upload") { updater.abandonUpload() }
        lifecycle.onExit("application list upload") { appList.abandon() }
    }

    /** The App asked this instance to attach to it again. */
    fun reattachApp() = bridge.reattach()

    /** Starts the background work; with [boot], Tekboot starts the rootd link and the updater itself. */
    fun start(boot: Boolean) {
        if (!boot) {
            rootd.start()
            updater.start()
        }
        bridge.start()
        permissions.start()
        scope.launch(Dispatchers.IO) {
            try {
                system.putSecureString("assistant", Endpoints.ASSISTANT_COMPONENT)
            } catch (failure: RpcException) {
                Log.w(TAG, "could not set the assistant component: ${failure.describe()}")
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

    suspend fun deployStatus(): DeployStatus =
        deploy.read()?.status ?: throw RpcException(ErrorCode.NOT_FOUND, "there is no deployment record")

    suspend fun snapshotPermissions() = permissions.snapshot()

    suspend fun repairPermissions() = permissions.repair()

    /** Waits for the App to confirm the handover; false means the timeout elapsed and it is still pending. */
    suspend fun awaitDeployComplete(timeout: Duration): Boolean =
        withTimeoutOrNull(timeout) {
            deploy.completed.await()
            true
        } ?: false

    private suspend fun rootdStatus(): RootdStatus? = withTimeoutOrNull(ROOTD_STATUS_TIMEOUT_MS) {
        val client = rootd.currentOrNull() ?: return@withTimeoutOrNull null
        try {
            RootdStatus(pid = client.pid, uid = client.uid, helpers = client.listHelpers())
        } catch (failure: RpcException) {
            // The status then reports rootd as missing; the log keeps why.
            Log.w(TAG, "could not read the tekrootd status", failure)
            null
        }
    }

    private companion object {
        const val TAG = "teksystemd"
        const val ROOTD_STATUS_TIMEOUT_MS = 2_000L
    }
}
