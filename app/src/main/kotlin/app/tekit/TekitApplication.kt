package app.tekit

import android.app.Application
import android.content.ComponentName
import android.content.pm.PackageManager
import app.tekit.companion.CompanionRuntime
import app.tekit.primary.PrimaryRuntime

internal interface MainProcessRuntime {
    val role: RuntimeRole
    fun start()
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

        val authority = ManagementAuthority(this)
        val resolvedRole = RoleResolver.resolve(this, authority::primaryAllowed)
        updateMainUserVpnEntry(resolvedRole)
        val assembled: MainProcessRuntime = when (resolvedRole) {
            RuntimeRole.PRIMARY -> PrimaryRuntime(this)
            RuntimeRole.COMPANION -> CompanionRuntime(this, authority)
            RuntimeRole.UNSUPPORTED -> return
        }
        runtime = assembled
        assembled.start()
    }

    private fun updateMainUserVpnEntry(role: RuntimeRole) {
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
