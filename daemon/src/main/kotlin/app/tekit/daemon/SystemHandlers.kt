package app.tekit.daemon

import android.app.IActivityManager
import android.content.ComponentName
import android.content.Intent
import android.os.PowerManager
import android.os.RemoteException
import android.os.ServiceManager
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Handlers
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.StartActivityParams
import app.tekit.protocol.describe

/**
 * The system actions the daemon provides for Primary: starting an activity in the Managed Profile
 * and rebooting.
 *
 * `system.startActivity` calls `IActivityManager.startActivityAsUser` directly with the daemon's
 * uid 1000 identity and a null calling package. The result describes dispatch, not whether the
 * target window is focused. `system.reboot` goes through the system Context's PowerManager, which
 * uid 1000 may call because it holds REBOOT. The server authorizes both calls against the Primary
 * attachment before dispatch.
 */
internal class SystemHandlers(private val runtime: DaemonRuntime) {
    fun register(handlers: Handlers) = with(handlers) {
        on(Methods.SystemStartActivity) { params -> startActivity(params) }
        on(Methods.SystemReboot) { reboot() }
    }

    /**
     * Starts [StartActivityParams.component] in the daemon's Managed Profile as uid 1000. The
     * component is validated before it becomes an explicit Intent. Activity Manager's dispatch
     * result must be one of the accepted codes in [requireActivityStartAccepted].
     */
    private fun startActivity(params: StartActivityParams) {
        val component = requireActivityComponent(params.component)
        val target = ComponentName.unflattenFromString(component)
            ?: throw RpcException(
                ErrorCode.BAD_REQUEST,
                "invalid activity component '$component': expected package/activity",
            )
        val intent = Intent().apply {
            setComponent(target)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val activityManager = IActivityManager.Stub.asInterface(
            ServiceManager.getService(ACTIVITY_SERVICE),
        ) ?: throw RpcException(ErrorCode.UNAVAILABLE, "the activity manager is unavailable")
        val result = try {
            activityManager.startActivityAsUser(
                null, null, intent, null, null, null, 0, 0, null, null, runtime.targetUserId,
            )
        } catch (failure: RemoteException) {
            throw RpcException(
                ErrorCode.UNAVAILABLE,
                "could not start $component: ${failure.describe()}",
                failure,
            )
        } catch (failure: SecurityException) {
            throw RpcException(
                ErrorCode.PERMISSION_DENIED,
                "not allowed to start $component: ${failure.describe()}",
                failure,
            )
        } catch (failure: RuntimeException) {
            throw RpcException(
                ErrorCode.INTERNAL,
                "could not start $component: ${failure.describe()}",
                failure,
            )
        }
        requireActivityStartAccepted(component, result)
    }

    /**
     * Reboots the device. The reply may never leave the daemon because the process dies with the
     * system; the App treats a lost reply after this call the same as the reply.
     */
    private fun reboot() {
        val power = runtime.system.getSystemService(PowerManager::class.java)
            ?: throw RpcException(ErrorCode.INTERNAL, "the system PowerManager is not available")
        try {
            power.reboot(null)
        } catch (failure: SecurityException) {
            throw RpcException(
                ErrorCode.PERMISSION_DENIED,
                "system.reboot was denied: ${failure.describe()}",
                failure,
            )
        } catch (failure: UnsupportedOperationException) {
            throw RpcException(
                ErrorCode.INTERNAL,
                "system.reboot is not supported: ${failure.describe()}",
                failure,
            )
        }
    }

    private companion object {
        const val ACTIVITY_SERVICE = "activity"
    }
}

/** Android 9 ActivityManager start result codes that describe a dispatched start. */
private const val START_SUCCESS = 0
private const val START_TASK_TO_FRONT = 2
private const val START_DELIVERED_TO_TOP = 3
private const val START_SWITCHES_CANCELED = 100

/**
 * The flattened `package/activity` pair an explicit Intent accepts. It must have exactly one
 * separator, a non-empty package and activity, and no whitespace.
 */
internal fun requireActivityComponent(component: String): String {
    val parts = component.split('/')
    val valid = component.isNotBlank() &&
        parts.size == 2 &&
        parts[0].isNotBlank() &&
        parts[1].isNotBlank() &&
        component.none { it.isWhitespace() }
    if (!valid) {
        throw RpcException(
            ErrorCode.BAD_REQUEST,
            "invalid activity component '$component': expected package/activity",
        )
    }
    return component
}

/**
 * Rejects an Activity Manager result that did not dispatch the explicit Intent. The server's
 * negative failure codes describe a missing activity, a denied caller or an unresolved Intent.
 */
internal fun requireActivityStartAccepted(component: String, result: Int) {
    if (result == START_SUCCESS || result == START_TASK_TO_FRONT ||
        result == START_DELIVERED_TO_TOP || result == START_SWITCHES_CANCELED
    ) {
        return
    }
    throw RpcException(
        ErrorCode.INTERNAL,
        "could not start $component: Activity Manager result $result",
    )
}
