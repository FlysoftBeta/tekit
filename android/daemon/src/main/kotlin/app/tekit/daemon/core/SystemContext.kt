package app.tekit.daemon.core

import android.app.AppOpsManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.os.Build
import android.os.PowerManager
import android.os.UserManager
import android.provider.Settings
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import java.lang.reflect.InvocationTargetException

/**
 * A system Context built inside app_process. It is what lets teksystemd send broadcasts, bind the
 * OEM SDK service, start the App, write secure settings and set app ops even though no package
 * context exists. Only teksystemd may use it; the process must have a prepared main Looper.
 */
internal class SystemContext private constructor(val context: Context) {
    fun appOpsMode(packageName: String, uid: Int, operation: String): Int {
        val manager = appOpsManager()
        return try {
            manager.checkOpNoThrow(operation, uid, packageName)
        } catch (failure: RuntimeException) {
            throw RpcException(ErrorCode.INTERNAL, "could not read app op $operation", failure)
        }
    }

    /** Grants one app op through the hidden `AppOpsManager.setMode` overloads. */
    fun allowAppOps(packageName: String, uid: Int, operation: String) {
        val manager = appOpsManager()
        try {
            val stringVariant = AppOpsManager::class.java.methods.firstOrNull { method ->
                method.name == "setMode" &&
                    method.parameterTypes.contentEquals(
                        arrayOf(String::class.java, Int::class.javaPrimitiveType, String::class.java, Int::class.javaPrimitiveType),
                    )
            }
            if (stringVariant != null) {
                stringVariant.invoke(manager, operation, uid, packageName, AppOpsManager.MODE_ALLOWED)
                return
            }
            val op = AppOpsManager::class.java.getMethod("strOpToOp", String::class.java).invoke(null, operation) as Int
            val intVariant = AppOpsManager::class.java.methods.firstOrNull { method ->
                method.name == "setMode" &&
                    method.parameterTypes.contentEquals(
                        arrayOf(Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, String::class.java, Int::class.javaPrimitiveType),
                    )
            } ?: throw RpcException(ErrorCode.INTERNAL, "AppOpsManager.setMode is unavailable")
            intVariant.invoke(manager, op, uid, packageName, AppOpsManager.MODE_ALLOWED)
        } catch (failure: InvocationTargetException) {
            throw reflectFailure("could not allow app op $operation", failure.targetException)
        } catch (failure: SecurityException) {
            throw RpcException(ErrorCode.PERMISSION_DENIED, "could not allow app op $operation", failure)
        } catch (failure: ReflectiveOperationException) {
            throw RpcException(ErrorCode.INTERNAL, "could not allow app op $operation: ${failure.message}", failure)
        }
    }

    fun secureString(key: String): String? = try {
        Settings.Secure.getString(context.contentResolver, key)
    } catch (failure: RuntimeException) {
        throw RpcException(ErrorCode.INTERNAL, "could not read Settings.Secure.$key", failure)
    }

    fun putSecureString(key: String, value: String) {
        val written = try {
            Settings.Secure.putString(context.contentResolver, key, value)
        } catch (failure: SecurityException) {
            throw RpcException(ErrorCode.PERMISSION_DENIED, "could not write Settings.Secure.$key", failure)
        } catch (failure: RuntimeException) {
            throw RpcException(ErrorCode.INTERNAL, "could not write Settings.Secure.$key", failure)
        }
        if (!written) {
            throw RpcException(ErrorCode.INTERNAL, "Settings.Secure.$key was not written")
        }
    }

    fun isUserUnlocked(): Boolean {
        val manager = context.getSystemService(UserManager::class.java)
            ?: throw RpcException(ErrorCode.INTERNAL, "user service is unavailable")
        return manager.isUserUnlocked
    }

    fun startApp() {
        val intent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setComponent(mainActivity())
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(intent)
        } catch (failure: RuntimeException) {
            throw RpcException(ErrorCode.INTERNAL, "could not start ${Endpoints.APP_PACKAGE}: ${failure.message}", failure)
        }
    }

    fun reboot() {
        val power = context.getSystemService(PowerManager::class.java)
            ?: throw RpcException(ErrorCode.INTERNAL, "power service is unavailable")
        try {
            power.reboot(null)
        } catch (failure: SecurityException) {
            throw RpcException(ErrorCode.PERMISSION_DENIED, "could not reboot the device", failure)
        } catch (failure: RuntimeException) {
            throw RpcException(ErrorCode.INTERNAL, "could not reboot the device", failure)
        }
    }

    fun sendRefreshDataBroadcast() {
        val intent = Intent(Endpoints.ACTION_REFRESH_SERVICE_DATA)
            .setComponent(refreshReceiver())
            .putExtra("isOnlyWhiteList", true)
            .putExtra("syncApplist", 1)
            .putExtra("serviceSyncWhiteUrl", true)
        try {
            context.sendBroadcast(intent)
        } catch (failure: RuntimeException) {
            throw RpcException(ErrorCode.INTERNAL, "could not send the MDM refresh broadcast", failure)
        }
    }

    fun registerReceiver(filter: IntentFilter, receiver: BroadcastReceiver) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                context.registerReceiver(receiver, filter)
            }
        } catch (failure: RuntimeException) {
            throw RpcException(ErrorCode.INTERNAL, "could not register a receiver for $filter", failure)
        }
    }

    fun bindService(intent: Intent, connection: ServiceConnection): Boolean = try {
        context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
    } catch (failure: SecurityException) {
        throw RpcException(ErrorCode.PERMISSION_DENIED, "could not bind ${intent.component}", failure)
    } catch (failure: RuntimeException) {
        throw RpcException(ErrorCode.INTERNAL, "could not bind ${intent.component}", failure)
    }

    fun unbindService(connection: ServiceConnection) {
        try {
            context.unbindService(connection)
        } catch (failure: IllegalArgumentException) {
            // The remote process may already be gone; the binding is released either way.
        }
    }

    private fun appOpsManager(): AppOpsManager = context.getSystemService(AppOpsManager::class.java)
        ?: throw RpcException(ErrorCode.INTERNAL, "app ops service is unavailable")

    private fun mainActivity(): ComponentName =
        ComponentName(Endpoints.APP_PACKAGE, "${Endpoints.APP_PACKAGE}.MainActivity")

    private fun refreshReceiver(): ComponentName {
        val parts = Endpoints.MDM_REFRESH_RECEIVER.split('/')
        return ComponentName(parts[0], parts[1])
    }

    private fun reflectFailure(message: String, cause: Throwable): RpcException = when (cause) {
        is SecurityException -> RpcException(ErrorCode.PERMISSION_DENIED, message, cause)
        else -> RpcException(ErrorCode.INTERNAL, "$message: ${cause.message}", cause)
    }

    companion object {
        fun create(): SystemContext = try {
            val threadClass = Class.forName("android.app.ActivityThread")
            val thread = threadClass.getMethod("systemMain").invoke(null)
            val context = threadClass.getMethod("getSystemContext").invoke(thread) as Context
            SystemContext(context)
        } catch (failure: InvocationTargetException) {
            throw RpcException(
                ErrorCode.INTERNAL,
                "could not create a system Context: ${failure.targetException.message}",
                failure.targetException,
            )
        } catch (failure: ReflectiveOperationException) {
            throw RpcException(
                ErrorCode.INTERNAL,
                "could not create a system Context: ${failure.message}",
                failure,
            )
        } catch (failure: LinkageError) {
            throw RpcException(ErrorCode.INTERNAL, "could not create a system Context: ${failure.message}", failure)
        }
    }
}
