package app.tekit.daemon.core.ensure

import android.app.AppOpsManager
import android.content.pm.PackageManager
import android.util.Log
import app.tekit.daemon.common.Framework
import app.tekit.daemon.core.SystemContext
import app.tekit.protocol.DevicePolicy
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe

/**
 * Keeps the VPN reserved for tekit: the OEM mdmservice cannot activate its own VPN, and the system
 * consent dialog (`VpnDialogs.ConfirmDialog`) is disabled while [DevicePolicy.blockVpnConsent] is
 * on. Teardown returns both to their defaults.
 */
internal class VpnExclusiveEnsurer(private val system: SystemContext) : Ensurer {
    override val id = "vpn-exclusive"

    /** The dialog follows the App's policy, so nothing is touched until it is pushed. */
    override val requiresPolicy = true

    override suspend fun apply(desired: DevicePolicy) {
        val mdmserviceUid = mdmserviceUidOrNull()
        if (mdmserviceUid != null && !observeMdmservice(mdmserviceUid)) {
            system.setAppOpsMode(
                Endpoints.MDM_SERVICE_PACKAGE,
                mdmserviceUid,
                Endpoints.APP_OP_ACTIVATE_VPN,
                AppOpsManager.MODE_IGNORED,
            )
        }
        setDialogEnabled(enabled = !desired.blockVpnConsent)
    }

    override suspend fun restore(desired: DevicePolicy) {
        val mdmserviceUid = mdmserviceUidOrNull()
        if (mdmserviceUid != null && observeMdmservice(mdmserviceUid)) {
            system.setAppOpsMode(
                Endpoints.MDM_SERVICE_PACKAGE,
                mdmserviceUid,
                Endpoints.APP_OP_ACTIVATE_VPN,
                AppOpsManager.MODE_DEFAULT,
            )
        }
        // The dialog is only touched when this ensurer disabled it.
        if (desired.blockVpnConsent) setDialogEnabled(enabled = true)
    }

    private fun observeMdmservice(uid: Int): Boolean = try {
        system.appOpsMode(Endpoints.MDM_SERVICE_PACKAGE, uid, Endpoints.APP_OP_ACTIVATE_VPN) ==
            AppOpsManager.MODE_IGNORED
    } catch (failure: RpcException) {
        Log.w(TAG, "could not read the mdmservice ACTIVATE_VPN app op: ${failure.describe()}")
        false
    }

    /** Enables or disables `VpnDialogs.ConfirmDialog`; skipped while the package or component is absent. */
    private fun setDialogEnabled(enabled: Boolean) {
        if (!vpnDialogsInstalled()) return
        val wanted = if (enabled) {
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        }
        val current = readDialogState() ?: return
        if (current == wanted) return
        system.setComponentEnabled(Endpoints.VPNDIALOGS_CONFIRM_DIALOG, wanted)
    }

    private fun vpnDialogsInstalled(): Boolean = try {
        Framework.packageUid(Endpoints.VPNDIALOGS_PACKAGE, Endpoints.USER_ID)
        true
    } catch (failure: RpcException) {
        if (failure.code != ErrorCode.NOT_FOUND) throw failure
        false
    }

    /** Null when the component cannot be found; any other failure reaches the caller. */
    private fun readDialogState(): Int? = try {
        system.componentEnabledSetting(Endpoints.VPNDIALOGS_CONFIRM_DIALOG)
    } catch (failure: RpcException) {
        if (failure.code != ErrorCode.NOT_FOUND) throw failure
        null
    }

    private companion object {
        const val TAG = "teksystemd-ensure"
    }
}
