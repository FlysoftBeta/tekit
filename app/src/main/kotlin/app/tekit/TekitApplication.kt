package app.tekit

import android.app.Application
import android.content.ComponentName
import android.content.pm.PackageManager
import android.util.Log
import app.tekit.companion.CompanionRuntime
import app.tekit.ipc.DaemonRegistry
import app.tekit.primary.PrimaryRuntime
import app.tekit.protocol.Endpoints
import app.tekit.sharing.PrimaryStatusSharing
import app.tekit.ui.PrimaryUx

internal interface MainProcessRuntime {
    val role: RuntimeRole
    fun onManagementLost()
}

/** Assembles the runtime for the main App process according to its Android user and authority. */
class TekitApplication : Application() {
    @Volatile
    private var runtime: MainProcessRuntime? = null
    @Volatile
    private var companionDockRequest: (() -> Boolean)? = null

    internal val managementChanges by lazy { ManagementChanges(this) }

    internal val role: RuntimeRole
        get() = runtime?.role ?: RuntimeRole.UNSUPPORTED

    internal val primaryRuntime: PrimaryRuntime
        get() = checkNotNull(runtime as? PrimaryRuntime)

    internal val primaryStatusSharing: PrimaryStatusSharing?
        get() = (runtime as? PrimaryRuntime)?.statusSharing

    internal val companionRuntime: CompanionRuntime?
        get() = runtime as? CompanionRuntime

    internal fun openDockFromCompanion(): Boolean = companionDockRequest?.invoke() ?: false

    override fun onCreate() {
        super.onCreate()
        if (Application.getProcessName() != packageName) return

        try {
            updateMainUserVpnEntry()
        } catch (failure: RuntimeException) {
            Log.w("TekitApplication", "Could not update the Main User VPN launcher", failure)
        }
        val authority = ManagementAuthority(this)
        if (!managementChanges.start { recheckManagement(authority) }) return
        when (authority.resolveRole()) {
            RuntimeRole.PRIMARY -> {
                val primary = PrimaryRuntime(this)
                val ux = PrimaryUx(this, primary)
                runtime = primary
                primary.start(ux::startFloatingDock)
                ux.startDock()
                companionDockRequest = { primary.openDockFromCompanion(ux::launchAssistDock) }
            }
            RuntimeRole.COMPANION -> {
                val companion = CompanionRuntime(this)
                runtime = companion
                companion.start()
            }
            RuntimeRole.UNSUPPORTED -> Unit
        }
    }

    private fun recheckManagement(authority: ManagementAuthority) {
        val active = runtime ?: return
        if (authority.resolveRole() == active.role) return
        DaemonRegistry.invalidateManagementAccess()
        active.onManagementLost()
    }

    private fun updateMainUserVpnEntry() {
        val mainUserVpn = ComponentName(this, MainUserVpnActivity::class.java)
        val entryState = if (currentUserId() == Endpoints.USER_ID) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        }
        if (packageManager.getComponentEnabledSetting(mainUserVpn) != entryState) {
            packageManager.setComponentEnabledSetting(mainUserVpn, entryState, PackageManager.DONT_KILL_APP)
        }
    }
}
