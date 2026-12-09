package app.tekit.daemon.core.ensure

import app.tekit.daemon.core.SystemContext
import app.tekit.protocol.DevicePolicy
import app.tekit.protocol.Endpoints

/** Keeps the App as the always-on VPN package with lockdown. Gated. */
internal class AlwaysOnVpnEnsurer(private val system: SystemContext) : Ensurer {
    override val id = "always-on-vpn"

    fun observePackage(): Boolean = system.secureString(Endpoints.SETTING_ALWAYS_ON_VPN_APP) == Endpoints.APP_PACKAGE

    fun observeLockdown(): Boolean {
        val value = system.secureString(Endpoints.SETTING_ALWAYS_ON_VPN_LOCKDOWN) ?: return false
        return value != "0" && value != "false"
    }

    override suspend fun apply(desired: DevicePolicy) {
        if (!observePackage()) {
            system.putSecureString(Endpoints.SETTING_ALWAYS_ON_VPN_APP, Endpoints.APP_PACKAGE)
        }
        if (!observeLockdown()) {
            system.putSecureString(Endpoints.SETTING_ALWAYS_ON_VPN_LOCKDOWN, "1")
        }
    }

    override suspend fun restore(desired: DevicePolicy) {
        if (!observePackage()) return
        system.putSecureString(Endpoints.SETTING_ALWAYS_ON_VPN_LOCKDOWN, "0")
        system.clearSecureString(Endpoints.SETTING_ALWAYS_ON_VPN_APP)
    }
}
