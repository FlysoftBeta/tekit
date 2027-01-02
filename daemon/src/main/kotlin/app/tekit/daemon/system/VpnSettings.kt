package app.tekit.daemon.system

import android.app.AppOpsManager
import android.content.ComponentName
import android.content.pm.PackageManager
import android.util.Log
import app.tekit.daemon.Lifecycle
import app.tekit.daemon.ensure.guardEnsure
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcError
import app.tekit.protocol.RpcException
import app.tekit.protocol.VpnRestoreFailure
import app.tekit.protocol.VpnRestoreStep
import app.tekit.protocol.describe

/** Owns the VPN settings used in steady state, hydration, suspension and removal. */
internal class VpnSettings(
    private val settings: SettingsStore,
    private val appOps: AppOps,
) {
    fun reconcile(permit: Lifecycle.Exclusive, packages: Packages?) {
        reconcileGate(permit, "vpn-app-op") {
            if (packages != null) reconcileAppOps(packages)
        }
        reconcileGate(permit, "vpn-consent") {
            if (packages != null) setConfirmDialog(packages, PackageManager.COMPONENT_ENABLED_STATE_DISABLED)
        }
        reconcileGate(permit, "vpn-icon") {
            settings.addIconBlacklist(VPN_ICON)
        }
        reconcileGate(permit, "always-on-vpn") {
            if (alwaysOnApp() != Endpoints.APP_PACKAGE) {
                settings.putSecure(ALWAYS_ON_APP, Endpoints.APP_PACKAGE)
            }
            if (lockdownSetting() != "1") settings.putSecure(LOCKDOWN, "1")
        }
    }

    private fun reconcileGate(permit: Lifecycle.Exclusive, id: String, action: () -> Unit) {
        permit.requireActive()
        guardEnsure(id, action)
    }

    fun appOpAllowed(appUid: Int): Boolean = appOps.checkOp(AppOps.ACTIVATE_VPN, appUid, Endpoints.APP_PACKAGE)

    fun alwaysOnApp(): String? = settings.secure(ALWAYS_ON_APP)

    fun lockdownSetting(): String? = settings.secure(LOCKDOWN)

    private fun reconcileAppOps(packages: Packages) {
        val appUid = packages.getPackageUid(Endpoints.APP_PACKAGE)
        if (!appOpAllowed(appUid)) {
            appOps.setMode(AppOps.ACTIVATE_VPN, appUid, Endpoints.APP_PACKAGE, AppOpsManager.MODE_ALLOWED)
        }
        val mdmserviceUid = try {
            packages.getPackageUid(Endpoints.MDM_SERVICE_PACKAGE)
        } catch (failure: RpcException) {
            if (failure.code == ErrorCode.NOT_FOUND) return
            throw failure
        }
        appOps.setMode(AppOps.ACTIVATE_VPN, mdmserviceUid, Endpoints.MDM_SERVICE_PACKAGE, AppOpsManager.MODE_IGNORED)
    }

    /** Clears the binding while Tekit owns it, stopping lockdown before clearing the package. */
    fun clearAlwaysOn() {
        if (alwaysOnApp() != Endpoints.APP_PACKAGE) return
        settings.putSecure(LOCKDOWN, null)
        settings.putSecure(ALWAYS_ON_APP, null)
    }

    fun restoreConfirmDialog(packages: Packages?) {
        val manager = packages ?: throw RpcException(ErrorCode.UNAVAILABLE, "the package service is not available")
        setConfirmDialog(manager, PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)
    }

    private fun setConfirmDialog(packages: Packages, state: Int) {
        try {
            packages.setComponentEnabledSettingIfNeeded(VPN_CONFIRM_DIALOG, state)
        } catch (failure: RpcException) {
            if (failure.code != ErrorCode.NOT_FOUND) throw failure
        } catch (_: IllegalArgumentException) {
            // The dialog package is absent on this device.
        }
    }

    fun restoreIcon() {
        settings.removeIconBlacklist(VPN_ICON)
    }

    /** Releases the VPN binding and permission overrides for the uninstall flow. */
    fun restoreForTeardown(packages: Packages?, appUid: Int?): List<VpnRestoreFailure> {
        val failures = mutableListOf<VpnRestoreFailure>()
        attempt(VpnRestoreStep.ALWAYS_ON, "clear tekit's always-on VPN", failures) {
            clearAlwaysOn()
        }
        restoreAppOps(packages, appUid, failures)
        attempt(VpnRestoreStep.CONFIRM_DIALOG, "restore the VPN confirmation dialog", failures) {
            restoreConfirmDialog(packages)
        }
        return failures
    }

    /** Restores the App's and, when installed, mdmservice's `activate_vpn` op. */
    private fun restoreAppOps(packages: Packages?, appUid: Int?, failures: MutableList<VpnRestoreFailure>) {
        if (appUid == null) {
            failures += toFailure(
                VpnRestoreStep.APP_OPS,
                "restore the App's activate_vpn app op",
                RpcException(ErrorCode.UNAVAILABLE, "the App is not attached"),
            )
        } else {
            attempt(VpnRestoreStep.APP_OPS, "restore the App's activate_vpn app op", failures) {
                appOps.setMode(
                    AppOps.ACTIVATE_VPN,
                    appUid,
                    Endpoints.APP_PACKAGE,
                    AppOpsManager.MODE_DEFAULT,
                )
            }
        }
        val manager = packages
        if (manager == null) {
            failures += toFailure(
                VpnRestoreStep.APP_OPS,
                "look up ${Endpoints.MDM_SERVICE_PACKAGE}",
                RpcException(ErrorCode.UNAVAILABLE, "the package service is not available"),
            )
            return
        }
        val mdmserviceUid = try {
            manager.getPackageUid(Endpoints.MDM_SERVICE_PACKAGE)
        } catch (failure: RpcException) {
            if (failure.code != ErrorCode.NOT_FOUND) {
                failures += toFailure(
                    VpnRestoreStep.APP_OPS,
                    "look up ${Endpoints.MDM_SERVICE_PACKAGE}",
                    failure,
                )
            }
            return
        }
        attempt(VpnRestoreStep.APP_OPS, "restore the MDM activate_vpn app op", failures) {
            appOps.setMode(
                AppOps.ACTIVATE_VPN,
                mdmserviceUid,
                Endpoints.MDM_SERVICE_PACKAGE,
                AppOpsManager.MODE_DEFAULT,
            )
        }
    }

    private inline fun attempt(
        step: VpnRestoreStep,
        what: String,
        failures: MutableList<VpnRestoreFailure>,
        block: () -> Unit,
    ) {
        try {
            block()
        } catch (failure: Exception) {
            Log.w(TAG, "$step: $what failed: ${failure.describe()}", failure)
            failures += toFailure(step, what, failure)
        }
    }

    private fun toFailure(
        step: VpnRestoreStep,
        what: String,
        failure: Exception,
    ): VpnRestoreFailure = VpnRestoreFailure(step, toError(what, failure))

    /** Keeps the failed operation's code and describes it the same way the teardown report does. */
    private fun toError(what: String, failure: Exception): RpcError {
        if (failure is RpcException) {
            val detail = failure.message?.takeIf { it.isNotBlank() } ?: failure.code.name
            return RpcError(failure.code, "$what: $detail")
        }
        return RpcError(ErrorCode.INTERNAL, "could not $what: ${failure.describe()}")
    }

    private companion object {
        const val TAG = "tekit-daemon-vpn-restore"
        const val ALWAYS_ON_APP = "always_on_vpn_app"
        const val LOCKDOWN = "always_on_vpn_lockdown"
        const val VPN_ICON = "vpn"
        private const val VPN_DIALOGS_PACKAGE = "com.android.vpndialogs"
        val VPN_CONFIRM_DIALOG = ComponentName(VPN_DIALOGS_PACKAGE, "$VPN_DIALOGS_PACKAGE.ConfirmDialog")
    }
}
