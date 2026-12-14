package app.tekit

import android.app.Application
import android.os.UserManager
import android.util.Log
import app.tekit.dock.DockController
import app.tekit.protocol.describe
import app.tekit.state.AppStateStore
import app.tekit.vpn.CompanionOwnerBridgeRegistry
import app.tekit.vpn.CompanionTunChannelRegistry
import app.tekit.vpn.VpnProcessMode
import java.io.File

/**
 * Process-level entry of the App.
 *
 * The app.tekit process constructs the runtime and resolves its role. Child processes (for example
 * a future WebView process) get an Application instance too; loading or writing `app-state.json`
 * there would race the owner, so [runtime] stays uninitialized outside `app.tekit`.
 *
 * The Primary's product state lives in device-protected storage because the daemon must be usable
 * before the first unlock; the Companion publishes a runtime default state without reading or
 * writing that file. The log buffer lives in shared storage and is opened after unlock by the
 * Primary. The resolved role selects the VPN process mode and the startup tracks armed through
 * [StartupCoordinator]: the Primary runs its own core VPN, the Companion follows the primary
 * user's always-on VPN with the forwarder, and Unsupported arms none.
 *
 * The role is resolved from the process user and the public profile list before any product
 * runtime exists. The VPN process mode and the daemon-backed TUN and connection-owner bridges are
 * installed before the startup coordinator can start the VPN service.
 */
class TekitApplication : Application() {
    lateinit var runtime: ProductRuntime
        private set

    /** The runtime role of this process; derived, never persisted. */
    lateinit var role: RuntimeRole
        private set

    override fun onCreate() {
        super.onCreate()
        if (Application.getProcessName() != packageName) return
        val deviceProtected = createDeviceProtectedStorageContext()
        StaleCaches.start(this, deviceProtected)
        val files = deviceProtected.filesDir
        role = RoleResolver.resolve(
            currentUserId = currentUserId(),
            profileCount = profileCount(),
        )
        // The VpnService reads this when it starts; false covers Primary and Unsupported.
        VpnProcessMode.forwarder = role == RuntimeRole.COMPANION
        runtime = ProductRuntime(
            store = AppStateStore(File(files, "app-state.json")),
            appContext = deviceProtected,
            logBufferFile = File(DaemonCommand.LOG_BUFFER_PATH),
            role = role,
        )
        CompanionTunChannelRegistry.channel = DaemonCompanionTunChannel(runtime.daemonClient)
        CompanionOwnerBridgeRegistry.bridge = DaemonCompanionOwnerBridge(runtime.daemonClient)
        runtime.start()
        // Boot, the accessibility service and an explicit Activity start all create this process;
        // the coordinator waits for the unlock itself, is idempotent across those entry points and
        // applies the same role gate.
        StartupCoordinator.start(this, runtime)
        // The AI key is read by the daemon; this follows each attach so a restarted daemon resumes.
        AiKeyToggle.start(this)
        // The dock is process state: arming it here loads the grid, icons and history before the
        // first opening, and child processes return above.
        DockController.start(this, runtime)
    }

    /** Reads the public profile list; a failed query is null, which resolves to Primary off user 0. */
    private fun profileCount(): Int? =
        try {
            getSystemService(UserManager::class.java)?.getUserProfiles()?.size
        } catch (failure: RuntimeException) {
            Log.w(TAG, "could not read the user profiles: ${failure.describe()}", failure)
            null
        }

    private companion object {
        const val TAG = "TekitApplication"
    }
}
