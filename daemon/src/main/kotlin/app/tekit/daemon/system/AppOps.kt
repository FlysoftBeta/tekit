package app.tekit.daemon.system

import android.app.AppOpsManager
import android.content.Context
import android.os.RemoteException
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.lang.reflect.InvocationTargetException

/**
 * AppOps reads use the public [AppOpsManager.checkOpNoThrow]; writes need the hidden `setMode`,
 * which exists as a string-op method on newer releases and an int-op method on older ones.
 */
internal class AppOps(context: Context) {
    private val manager: AppOpsManager =
        context.getSystemService(AppOpsManager::class.java)
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "the app ops manager is unavailable")

    fun checkOp(operation: String, uid: Int, packageName: String): Boolean =
        mapped("check app op $operation for $packageName") {
            manager.checkOpNoThrow(operation, uid, packageName) == AppOpsManager.MODE_ALLOWED
        }

    /** The current mode of one app op; one of the `AppOpsManager.MODE_*` values. */
    fun mode(operation: String, uid: Int, packageName: String): Int =
        mapped("read app op $operation for $packageName") {
            manager.checkOpNoThrow(operation, uid, packageName)
        }

    fun setMode(operation: String, uid: Int, packageName: String, mode: Int) {
        mapped("set app op $operation for $packageName") {
            val stringOverload = AppOpsManager::class.java.methods.firstOrNull { candidate ->
                candidate.name == "setMode" &&
                    candidate.parameterTypes.contentEquals(STRING_SET_MODE)
            }
            if (stringOverload != null) {
                stringOverload.invoke(manager, operation, uid, packageName, mode)
                return@mapped
            }
            val op = AppOpsManager::class.java
                .getMethod("strOpToOp", String::class.java)
                .invoke(null, operation) as? Int
                ?: throw RpcException(ErrorCode.INTERNAL, "no app op for $operation")
            val intOverload = AppOpsManager::class.java.methods.firstOrNull { candidate ->
                candidate.name == "setMode" &&
                    candidate.parameterTypes.contentEquals(INT_SET_MODE)
            } ?: throw RpcException(ErrorCode.INTERNAL, "AppOpsManager has no usable setMode")
            intOverload.invoke(manager, op, uid, packageName, mode)
        }
    }

    private inline fun <T> mapped(what: String, block: () -> T): T = try {
        block()
    } catch (failure: InvocationTargetException) {
        throw mapFailure(what, failure.targetException ?: failure)
    } catch (failure: SecurityException) {
        throw mapFailure(what, failure)
    } catch (failure: RemoteException) {
        throw mapFailure(what, failure)
    } catch (failure: IllegalArgumentException) {
        throw mapFailure(what, failure)
    } catch (failure: ReflectiveOperationException) {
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

        private val STRING_SET_MODE: Array<Class<*>> = arrayOf(
            String::class.java,
            Int::class.javaPrimitiveType!!,
            String::class.java,
            Int::class.javaPrimitiveType!!,
        )
        private val INT_SET_MODE: Array<Class<*>> = arrayOf(
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
            String::class.java,
            Int::class.javaPrimitiveType!!,
        )
    }
}
