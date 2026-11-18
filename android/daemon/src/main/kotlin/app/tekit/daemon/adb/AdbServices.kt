package app.tekit.daemon.adb

import android.app.AppOpsManager
import android.content.pm.IPackageManager
import android.net.IVpnManager
import android.os.Build
import android.os.RemoteException
import android.os.ServiceManager
import app.tekit.protocol.AlwaysOnVpn
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.ResolveUidParams
import app.tekit.protocol.ResolveUidResult
import app.tekit.protocol.RpcException
import com.android.internal.app.IAppOpsService
import java.lang.reflect.InvocationTargetException

internal object AdbServices {
    private const val OWNER_USER_ID = 0

    fun resolveUid(params: ResolveUidParams): ResolveUidResult = frameworkCall("package manager query failed") {
        ResolveUidResult(params.packageName, packageUid(params.packageName, params.userId))
    }

    fun setAlwaysOnVpn(params: AlwaysOnVpn): Unit = frameworkCall("could not set always-on VPN") {
        val packageName = params.packageName
        if (packageName != null) {
            val uid = packageUid(packageName, OWNER_USER_ID)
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

    fun getAlwaysOnVpn(): AlwaysOnVpn = frameworkCall("could not read always-on VPN") {
        val manager = vpnManager()
        AlwaysOnVpn(
            manager.getAlwaysOnVpnPackage(OWNER_USER_ID),
            manager.isVpnLockdownEnabled(OWNER_USER_ID),
            manager.getVpnLockdownAllowlist(OWNER_USER_ID).orEmpty(),
        )
    }

    private fun packageUid(packageName: String, userId: Int): Int {
        if (packageName.isBlank()) {
            throw RpcException(ErrorCode.BAD_REQUEST, "package name is blank")
        }
        val manager = IPackageManager.Stub.asInterface(ServiceManager.getService("package"))
            ?: throw RpcException(ErrorCode.INTERNAL, "package manager is unavailable")
        val uid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            manager.getPackageUid(packageName, 0L, userId)
        } else {
            manager.getPackageUid(packageName, 0, userId)
        }
        if (uid == -1) {
            throw RpcException(ErrorCode.NOT_FOUND, "package $packageName not found")
        }
        return uid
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

    private inline fun <T> frameworkCall(message: String, action: () -> T): T = try {
        action()
    } catch (failure: SecurityException) {
        throw RpcException(ErrorCode.PERMISSION_DENIED, failure.message ?: failure.toString(), failure)
    } catch (failure: RemoteException) {
        throw RpcException(ErrorCode.INTERNAL, message, failure)
    }
}
