package app.tekit

import android.app.Application
import android.content.ComponentName
import android.content.pm.PackageManager
import android.os.UserManager
import android.util.Log
import app.tekit.dock.DockController
import app.tekit.protocol.describe
import app.tekit.state.AppStateStore
import app.tekit.vpn.CrossProfileVpnRole
import app.tekit.vpn.CrossProfileVpnSession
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
 * [StartupCoordinator]. The Primary runs the core VPN and the Companion forwards the main-user
 * TUN through the cross-profile VPN session.
 *
 * The role is resolved from the process user and the public profile list before any product
 * runtime exists. The VPN process mode and the cross-profile session are installed before VPN
 * service startup.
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
        val mainUserVpn = ComponentName(this, MainUserVpnActivity::class.java)
        val entryState = if (role == RuntimeRole.COMPANION) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        }
        if (packageManager.getComponentEnabledSetting(mainUserVpn) != entryState) {
            packageManager.setComponentEnabledSetting(mainUserVpn, entryState, PackageManager.DONT_KILL_APP)
        }
        // The VpnService reads this when it starts; false covers Primary and Unsupported.
        VpnProcessMode.forwarder = role == RuntimeRole.COMPANION
        when (role) {
            RuntimeRole.PRIMARY -> CrossProfileVpnSession.install(this, CrossProfileVpnRole.PRIMARY)
            RuntimeRole.COMPANION -> CrossProfileVpnSession.install(this, CrossProfileVpnRole.COMPANION)
            RuntimeRole.UNSUPPORTED -> Unit
        }
        runtime = ProductRuntime(
            store = AppStateStore(File(files, "app-state.json")),
            appContext = deviceProtected,
            logBufferFile = File(DaemonCommand.LOG_BUFFER_PATH),
            role = role,
        )
        runtime.start()
        // Boot, the accessibility service and an explicit Activity start all create this process;
        // the coordinator waits for the unlock itself, is idempotent across those entry points and
        // applies the same role gate.
        StartupCoordinator.start(this, runtime)
        // The dock is process state of the managed Primary: arming it here loads the grid, icons
        // and history before the first opening. The Companion and Unsupported roles host no dock.
        if (role == RuntimeRole.PRIMARY) {
            DockController.start(this, runtime)
        }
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
