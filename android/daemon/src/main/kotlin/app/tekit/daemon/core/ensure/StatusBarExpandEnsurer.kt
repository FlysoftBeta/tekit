package app.tekit.daemon.core.ensure

import app.tekit.daemon.core.SettingsSecure
import app.tekit.protocol.DevicePolicy
import app.tekit.protocol.Endpoints

/** Keeps the OEM `show_navigationbar` setting set while [DevicePolicy.allowStatusBarExpand] is on, cleared otherwise. */
internal class StatusBarExpandEnsurer : Ensurer {
    override val id = "status-bar-expand"
    override val requiresPolicy = true

    override suspend fun apply(desired: DevicePolicy) {
        val current = SettingsSecure.getSystem(Endpoints.SETTING_SHOW_NAVIGATIONBAR)
        if (desired.allowStatusBarExpand) {
            if (current != "1") SettingsSecure.putSystem(Endpoints.SETTING_SHOW_NAVIGATIONBAR, "1")
        } else if (current != null) {
            SettingsSecure.clearSystem(Endpoints.SETTING_SHOW_NAVIGATIONBAR)
        }
    }

    override suspend fun restore(desired: DevicePolicy) {
        SettingsSecure.clearSystem(Endpoints.SETTING_SHOW_NAVIGATIONBAR)
    }
}
