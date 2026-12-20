package app.tekit

import android.app.Application
import android.content.ComponentName
import android.content.pm.PackageManager
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import app.tekit.companion.CompanionRuntime
import app.tekit.companion.CompanionVpnStartup
import app.tekit.companion.activation.ActivationController
import app.tekit.dock.DockController
import app.tekit.ipc.DaemonCommand
import app.tekit.primary.PrimaryVpnStartup
import app.tekit.primary.ProductRuntime
import app.tekit.primary.StaleCaches
import app.tekit.protocol.Endpoints
import app.tekit.state.AppStateStore
import app.tekit.ui.ManagementUiAuthority
import app.tekit.vpn.CrossProfileVpnRole
import app.tekit.vpn.CrossProfileVpnSession
import app.tekit.vpn.ForwarderBackhaul
import app.tekit.vpn.ForwarderBackhaulRegistry
import app.tekit.vpn.VpnProcessMode
import java.io.File

/** Assembles the runtime for the main App process according to its Android user and authority. */
class TekitApplication : Application() {
    internal var role = RuntimeRole.UNSUPPORTED
        private set

    private var productRuntime: ProductRuntime? = null
    internal val primaryRuntime: ProductRuntime
        get() = checkNotNull(productRuntime)

    internal var companionRuntime: CompanionRuntime? = null
        private set

    override fun onCreate() {
        super.onCreate()
        if (Application.getProcessName() != packageName) return

        val authority = ManagementUiAuthority(this)
        role = RoleResolver.resolve(currentUserId(), ::sharesMainUserProfileGroup, authority::primaryAllowed)
        updateMainUserVpnEntry()
        when (role) {
            RuntimeRole.PRIMARY -> {
                val deviceProtected = createDeviceProtectedStorageContext()
                StaleCaches.start(this, deviceProtected)
                VpnProcessMode.current = VpnProcessMode.CORE
                CrossProfileVpnSession.install(this, CrossProfileVpnRole.PRIMARY)
                val runtime = ProductRuntime(
                    store = AppStateStore(File(deviceProtected.filesDir, AppStateStore.FILE_NAME)),
                    appContext = deviceProtected,
                    logBufferFile = File(DaemonCommand.LOG_BUFFER_PATH),
                )
                productRuntime = runtime
                runtime.start()
                PrimaryVpnStartup.start(this, runtime)
                DockController.start(this, runtime)
            }
            RuntimeRole.COMPANION -> {
                companionRuntime = CompanionRuntime()
                ActivationController.start(this)
                if (authority.mainUserVpnAllowed()) {
                    CrossProfileVpnSession.install(this, CrossProfileVpnRole.COMPANION)
                    val sessionBackhaul = ForwarderBackhaulRegistry.backhaul
                    ForwarderBackhaulRegistry.backhaul = ForwarderBackhaul {
                        authority.mainUserVpnAllowed() && sessionBackhaul.isAvailable()
                    }
                    VpnProcessMode.current = VpnProcessMode.FORWARDER
                    CompanionVpnStartup.start(this)
                }
            }
            RuntimeRole.UNSUPPORTED -> Unit
        }
    }

    /** A failed or incomplete profile query cannot admit a non-main user. */
    private fun sharesMainUserProfileGroup(): Boolean {
        val profiles = getSystemService(UserManager::class.java)?.userProfiles ?: return false
        val mainUser = UserHandle.getUserHandleForUid(Endpoints.USER_ID * Endpoints.USER_ID_RANGE)
        return Process.myUserHandle() in profiles && mainUser in profiles
    }

    private fun updateMainUserVpnEntry() {
        val mainUserVpn = ComponentName(this, MainUserVpnActivity::class.java)
        val entryState = if (role == RuntimeRole.COMPANION) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        }
        if (packageManager.getComponentEnabledSetting(mainUserVpn) != entryState) {
            packageManager.setComponentEnabledSetting(mainUserVpn, entryState, PackageManager.DONT_KILL_APP)
        }
    }
}
