package app.tekit.daemon.core

import android.app.AppOpsManager
import android.content.Context
import app.tekit.daemon.mdm.MdmStore

/** Reverses the settings and catalogue rows tekit owns. It does not uninstall the App. */
internal class Teardown(private val context: Context) {
    fun run() {
        step("accessibility") {
            SettingsStore.removeSecureComponent(
                SettingsStore.ACCESSIBILITY_SERVICES,
                "app.tekit/app.tekit.EngineerModeActivationService",
            )
            if (SettingsStore.secure(SettingsStore.ACCESSIBILITY_SERVICES).isNullOrBlank()) {
                SettingsStore.putSecure(SettingsStore.ACCESSIBILITY_ENABLED, "0")
            }
        }
        step("assistant") { SettingsStore.putSecure(SettingsStore.ASSISTANT, null) }
        step("always-on vpn") {
            SettingsStore.putSecure(SettingsStore.ALWAYS_ON_VPN_APP, null)
            SettingsStore.putSecure(SettingsStore.ALWAYS_ON_VPN_LOCKDOWN, null)
        }
        step("vpn icon") {
            SettingsStore.removeSecureCommaValue(SettingsStore.ICON_BLACKLIST, "vpn")
        }
        step("install whitelist") { SettingsStore.removeInstallWhitelisted(listOf(APP_PACKAGE)) }
        step("persistent apps") { SettingsStore.removePersistentApps(listOf(APP_PACKAGE)) }
        step("helper policies") {
            MdmStore.removeHelperPolicy(MdmStore.USB_DEVICE_POLICY)
            MdmStore.removeHelperPolicy(MdmStore.BLUETOOTH_DEVICE_POLICY)
        }
        step("app op") {
            val uid = context.packageManager.getPackageUid(APP_PACKAGE, 0)
            if (uid > 0) AppOps.setMode(context, APP_PACKAGE, uid, AppOpsManager.MODE_DEFAULT)
        }
        step("catalogue") { MdmStore.remove(APP_PACKAGE) }
    }

    private inline fun step(name: String, block: () -> Unit) {
        try {
            block()
        } catch (failure: Throwable) {
            android.util.Log.w("tekit-daemon-teardown", "teardown $name failed", failure)
        }
    }

    private companion object {
        const val APP_PACKAGE = "app.tekit"
    }
}
