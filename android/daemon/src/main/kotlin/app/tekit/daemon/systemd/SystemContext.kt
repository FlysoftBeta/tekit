package app.tekit.daemon.systemd

import android.app.AppOpsManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.provider.Settings
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException

/**
 * A system Context built inside app_process. It is what lets teksystemd send broadcasts, bind the
 * OEM SDK service and read secure settings with the plain Java API even though no package context
 * exists. The process must have a prepared main Looper; [SystemdMain] guarantees that.
 */
internal class SystemContext private constructor(val context: Context) {
    fun appOpsMode(packageName: String, uid: Int, operation: String): Int {
        val manager = context.getSystemService(AppOpsManager::class.java)
            ?: throw RpcException(ErrorCode.INTERNAL, "app ops service is unavailable")
        return try {
            manager.checkOpNoThrow(operation, uid, packageName)
        } catch (failure: RuntimeException) {
            throw RpcException(ErrorCode.INTERNAL, "could not read app op $operation", failure)
        }
    }

    fun secureString(key: String): String? = try {
        Settings.Secure.getString(context.contentResolver, key)
    } catch (failure: RuntimeException) {
        throw RpcException(ErrorCode.INTERNAL, "could not read Settings.Secure.$key", failure)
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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(receiver, filter)
        }
    }

    fun bindService(intent: Intent, connection: android.content.ServiceConnection): Boolean =
        context.bindService(intent, connection, Context.BIND_AUTO_CREATE)

    fun unbindService(connection: android.content.ServiceConnection) {
        try {
            context.unbindService(connection)
        } catch (failure: IllegalArgumentException) {
            // The remote process may already be gone; the binding is released either way.
        }
    }

    private fun refreshReceiver(): ComponentName {
        val parts = Endpoints.MDM_REFRESH_RECEIVER.split('/')
        return ComponentName(parts[0], parts[1])
    }

    companion object {
        fun create(): SystemContext = try {
            val threadClass = Class.forName("android.app.ActivityThread")
            val thread = threadClass.getMethod("systemMain").invoke(null)
            val context = threadClass.getMethod("getSystemContext").invoke(thread) as Context
            SystemContext(context)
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
