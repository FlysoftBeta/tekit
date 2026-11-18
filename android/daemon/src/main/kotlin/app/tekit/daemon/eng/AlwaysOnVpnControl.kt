package app.tekit.daemon.eng

import android.app.AppOpsManager
import android.net.IVpnManager
import android.os.ServiceManager
import app.tekit.daemon.common.Framework
import app.tekit.protocol.AlwaysOnVpn
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.WorkMode
import com.android.internal.app.IAppOpsService
import java.lang.reflect.InvocationTargetException

/**
 * Always-on VPN through `IVpnManager`. The calls require CONTROL_ALWAYS_ON_VPN, a signature
 * permission the shell uid does not hold, so they run in eng and only in ROOT mode.
 */
internal class AlwaysOnVpnControl(private val mode: WorkMode) {
    fun set(params: AlwaysOnVpn): Unit = Framework.call("could not set always-on VPN") {
        requireRoot()
        val packageName = params.packageName
        if (packageName != null) {
            // Lets the VPN service start without the consent dialog.
            val uid = Framework.packageUid(packageName, OWNER_USER_ID)
            val appOps = IAppOpsService.Stub.asInterface(ServiceManager.getService("appops"))
                ?: throw RpcException(ErrorCode.INTERNAL, "app ops service is unavailable")
            appOps.setMode(activateVpnOp(), uid, packageName, AppOpsManager.MODE_ALLOWED)
        }
        val applied = vpnManager().setAlwaysOnVpnPackage(
            OWNER_USER_ID,
            packageName,
            packageName != null && params.lockdown,
            if (packageName == null) emptyList() else params.lockdownAllowlist,
        )
        if (!applied) {
            throw RpcException(ErrorCode.BAD_REQUEST, "VPN manager rejected the always-on VPN configuration")
        }
    }

    fun get(): AlwaysOnVpn = Framework.call("could not read always-on VPN") {
        requireRoot()
        val manager = vpnManager()
        AlwaysOnVpn(
            manager.getAlwaysOnVpnPackage(OWNER_USER_ID),
            manager.isVpnLockdownEnabled(OWNER_USER_ID),
            manager.getVpnLockdownAllowlist(OWNER_USER_ID).orEmpty(),
        )
    }

    private fun requireRoot() {
        if (mode != WorkMode.ROOT) {
            throw RpcException(ErrorCode.UNSUPPORTED_MODE, "always-on VPN control needs ROOT mode")
        }
    }

    private fun vpnManager(): IVpnManager =
        IVpnManager.Stub.asInterface(ServiceManager.getService("vpn_management"))
            ?: throw RpcException(ErrorCode.INTERNAL, "VPN manager is unavailable")

    private fun activateVpnOp(): Int = try {
        AppOpsManager::class.java.getMethod("strOpToOp", String::class.java)
            .invoke(null, "android:activate_vpn") as Int
    } catch (failure: InvocationTargetException) {
        throw failure.targetException
    } catch (failure: ReflectiveOperationException) {
        throw RpcException(ErrorCode.INTERNAL, "could not resolve ACTIVATE_VPN app-op", failure)
    }

    private companion object {
        const val OWNER_USER_ID = 0
    }
}
