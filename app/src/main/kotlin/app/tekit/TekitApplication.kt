package app.tekit

import android.app.Application
import android.content.ComponentName
import android.content.pm.PackageManager
import app.tekit.companion.CompanionRuntime
import app.tekit.primary.PrimaryRuntime
import app.tekit.protocol.Endpoints
import app.tekit.ui.PrimaryUx

internal interface MainProcessRuntime {
    val role: RuntimeRole
}

/** Assembles the runtime for the main App process according to its Android user and authority. */
class TekitApplication : Application() {
    @Volatile
    private var runtime: MainProcessRuntime? = null

    internal val role: RuntimeRole
        get() = runtime?.role ?: RuntimeRole.UNSUPPORTED

    internal val primaryRuntime: PrimaryRuntime
        get() = checkNotNull(runtime as? PrimaryRuntime)

    internal val companionRuntime: CompanionRuntime?
        get() = runtime as? CompanionRuntime

    override fun onCreate() {
        super.onCreate()
        if (Application.getProcessName() != packageName) return

        updateMainUserVpnEntry()
        when (ManagementAuthority(this).resolveRole()) {
            RuntimeRole.PRIMARY -> {
                val primary = PrimaryRuntime(this)
                val ux = PrimaryUx(this, primary)
                runtime = primary
                primary.start(ux::startFloatingDock)
                ux.startDock()
            }
            RuntimeRole.COMPANION -> {
                val companion = CompanionRuntime(this)
                runtime = companion
                companion.start()
            }
            RuntimeRole.UNSUPPORTED -> Unit
        }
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
