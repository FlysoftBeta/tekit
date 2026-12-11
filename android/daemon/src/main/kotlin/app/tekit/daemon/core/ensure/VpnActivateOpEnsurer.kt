package app.tekit.daemon.core.ensure

import android.app.AppOpsManager
import android.util.Log
import app.tekit.daemon.core.SystemContext
import app.tekit.protocol.DevicePolicy
import app.tekit.protocol.Endpoints
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe

/** Keeps AppOps `ACTIVATE_VPN` allowed for the App; the op goes with the package, so there is no restore. Gated. */
internal class VpnActivateOpEnsurer(private val system: SystemContext) : Ensurer {
    override val id = "vpn-activate-op"

    fun observe(appUid: Int): Boolean = try {
        system.appOpsMode(Endpoints.APP_PACKAGE, appUid, Endpoints.APP_OP_ACTIVATE_VPN) ==
            AppOpsManager.MODE_ALLOWED
    } catch (failure: RpcException) {
        Log.w(TAG, "could not read the ACTIVATE_VPN app op: ${failure.describe()}")
        false
    }

    override suspend fun apply(desired: DevicePolicy) {
        val appUid = appUidOrNull() ?: return
        if (!observe(appUid)) {
            system.setAppOpsMode(Endpoints.APP_PACKAGE, appUid, Endpoints.APP_OP_ACTIVATE_VPN, AppOpsManager.MODE_ALLOWED)
        }
    }

    private companion object {
        const val TAG = "teksystemd-ensure"
    }
}
