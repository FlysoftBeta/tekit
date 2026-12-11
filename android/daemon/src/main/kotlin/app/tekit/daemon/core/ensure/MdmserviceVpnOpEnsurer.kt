package app.tekit.daemon.core.ensure

import android.app.AppOpsManager
import android.util.Log
import app.tekit.daemon.core.SystemContext
import app.tekit.protocol.DevicePolicy
import app.tekit.protocol.Endpoints
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe

/**
 * Keeps AppOps `ACTIVATE_VPN` ignored for the OEM mdmservice, so its VPN cannot take the VPN slot
 * from tekit. Not gated; teardown returns the op to the OEM default.
 */
internal class MdmserviceVpnOpEnsurer(private val system: SystemContext) : Ensurer {
    override val id = "mdmservice-vpn-op"

    fun observe(uid: Int): Boolean = try {
        system.appOpsMode(Endpoints.MDM_SERVICE_PACKAGE, uid, Endpoints.APP_OP_ACTIVATE_VPN) ==
            AppOpsManager.MODE_IGNORED
    } catch (failure: RpcException) {
        Log.w(TAG, "could not read the mdmservice ACTIVATE_VPN app op: ${failure.describe()}")
        false
    }

    override suspend fun apply(desired: DevicePolicy) {
        val uid = mdmserviceUidOrNull() ?: return
        if (!observe(uid)) {
            system.setAppOpsMode(
                Endpoints.MDM_SERVICE_PACKAGE,
                uid,
                Endpoints.APP_OP_ACTIVATE_VPN,
                AppOpsManager.MODE_IGNORED,
            )
        }
    }

    override suspend fun restore(desired: DevicePolicy) {
        val uid = mdmserviceUidOrNull() ?: return
        if (observe(uid)) {
            system.setAppOpsMode(
                Endpoints.MDM_SERVICE_PACKAGE,
                uid,
                Endpoints.APP_OP_ACTIVATE_VPN,
                AppOpsManager.MODE_DEFAULT,
            )
        }
    }

    private companion object {
        const val TAG = "teksystemd-ensure"
    }
}
