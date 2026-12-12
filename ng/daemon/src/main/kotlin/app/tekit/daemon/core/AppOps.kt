package app.tekit.daemon.core

import android.app.AppOpsManager
import android.content.Context
import android.util.Log
import java.lang.reflect.InvocationTargetException

/** AppOpsManager.setMode has two shapes across Android 9–14; try the string shape first. */
internal object AppOps {
    private const val TAG = "tekit-daemon-appops"
    const val ACTIVATE_VPN = "android:activate_vpn"

    fun allowed(context: Context, packageName: String, uid: Int, operation: String = ACTIVATE_VPN): Boolean {
        val manager = context.getSystemService(AppOpsManager::class.java) ?: return false
        return try {
            manager.checkOpNoThrow(operation, uid, packageName) == AppOpsManager.MODE_ALLOWED
        } catch (failure: RuntimeException) {
            Log.w(TAG, "could not read $operation for $packageName", failure)
            false
        }
    }

    fun setMode(context: Context, packageName: String, uid: Int, mode: Int, operation: String = ACTIVATE_VPN) {
        val manager = context.getSystemService(AppOpsManager::class.java)
            ?: throw IllegalStateException("app ops service is unavailable")
        try {
            val stringVariant = AppOpsManager::class.java.methods.firstOrNull { method ->
                method.name == "setMode" &&
                    method.parameterTypes.contentEquals(
                        arrayOf(
                            String::class.java,
                            Int::class.javaPrimitiveType,
                            String::class.java,
                            Int::class.javaPrimitiveType,
                        ),
                    )
            }
            if (stringVariant != null) {
                stringVariant.invoke(manager, operation, uid, packageName, mode)
                return
            }
            val op = AppOpsManager::class.java.getMethod("strOpToOp", String::class.java)
                .invoke(null, operation) as Int
            val intVariant = AppOpsManager::class.java.methods.firstOrNull { method ->
                method.name == "setMode" &&
                    method.parameterTypes.contentEquals(
                        arrayOf(
                            Int::class.javaPrimitiveType,
                            Int::class.javaPrimitiveType,
                            String::class.java,
                            Int::class.javaPrimitiveType,
                        ),
                    )
            } ?: throw IllegalStateException("AppOpsManager.setMode is unavailable")
            intVariant.invoke(manager, op, uid, packageName, mode)
        } catch (failure: InvocationTargetException) {
            throw IllegalStateException("could not set $operation for $packageName", failure.targetException)
        } catch (failure: ReflectiveOperationException) {
            throw IllegalStateException("could not set $operation for $packageName", failure)
        }
    }
}
