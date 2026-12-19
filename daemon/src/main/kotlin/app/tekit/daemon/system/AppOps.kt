package app.tekit.daemon.system

import android.app.AppOpsManager
import android.content.Context
import android.os.RemoteException
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe

/** Reads AppOps state for the permission report. */
internal class AppOps(context: Context) {
    private val manager: AppOpsManager =
        context.getSystemService(AppOpsManager::class.java)
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "the app ops manager is unavailable")

    fun checkOp(operation: String, uid: Int, packageName: String): Boolean =
        mapped("check app op $operation for $packageName") {
            manager.checkOpNoThrow(operation, uid, packageName) == AppOpsManager.MODE_ALLOWED
        }

    private inline fun <T> mapped(what: String, block: () -> T): T = try {
        block()
    } catch (failure: SecurityException) {
        throw mapFailure(what, failure)
    } catch (failure: RemoteException) {
        throw mapFailure(what, failure)
    } catch (failure: IllegalArgumentException) {
        throw mapFailure(what, failure)
    } catch (failure: LinkageError) {
        throw mapFailure(what, failure)
    } catch (failure: RuntimeException) {
        throw mapFailure(what, failure)
    }

    private fun mapFailure(what: String, failure: Throwable): RpcException {
        if (failure is RpcException) {
            return failure
        }
        val code = when (failure) {
            is SecurityException -> ErrorCode.PERMISSION_DENIED
            is RemoteException -> ErrorCode.UNAVAILABLE
            is IllegalArgumentException -> ErrorCode.BAD_REQUEST
            else -> ErrorCode.INTERNAL
        }
        return RpcException(code, "could not $what: ${failure.describe()}", failure)
    }

    companion object {
        const val ACTIVATE_VPN = "android:activate_vpn"
    }
}
