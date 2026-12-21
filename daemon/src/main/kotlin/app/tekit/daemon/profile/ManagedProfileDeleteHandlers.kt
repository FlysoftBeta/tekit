package app.tekit.daemon.profile

import android.os.SystemClock
import android.util.Log
import app.tekit.daemon.DaemonRuntime
import app.tekit.daemon.DaemonTarget
import app.tekit.daemon.companion.recoverInterruptedCompanionSetup
import app.tekit.daemon.ensure.EnsureTargets
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Handlers
import app.tekit.protocol.ManagedProfileDeleteResult
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException

/** Deletes the daemon's managed profile and confirms its absence under the dispatcher's exclusive gate. */
internal class ManagedProfileDeleteHandlers(private val runtime: DaemonRuntime) {
    fun register(handlers: Handlers) = with(handlers) {
        on(Methods.ManagedProfileDelete) { delete() }
    }

    private fun delete(): ManagedProfileDeleteResult {
        val binding = runtime.requirePrimaryBinding()
        if (!DaemonTarget.isValid(runtime.targetUserId)) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "managedProfile.delete requires a managed daemon target",
            )
        }
        val operation = ManagedProfileDelete(
            targetUserId = runtime.targetUserId,
            devices = ProfileDevices(runtime.system),
            recoverCompanionSetup = {
                recoverInterruptedCompanionSetup(runtime, binding)
                runtime.requireCurrentPrimary(binding)
            },
            readMainVpnProvider = { runtime.mainScope.settings.secure(EnsureTargets.ALWAYS_ON_VPN_APP) },
            readMarker = { runtime.mainScope.settings.global(Endpoints.MANAGED_PROFILE_USER_KEY) },
            writeMarker = { value ->
                runtime.mainScope.settings.putGlobal(Endpoints.MANAGED_PROFILE_USER_KEY, value)
            },
            stopMainEnsure = { runtime.mainScope.ensureEngine?.stop() },
            scheduleShutdown = runtime::scheduleShutdown,
            recordError = { message ->
                runtime.recordError(message)
                Log.e(TAG, message)
            },
            log = { message -> Log.i(TAG, message) },
            waitForDeletion = { SystemClock.sleep(PROFILE_DELETE_CONFIRM_INTERVAL_MS) },
        )
        return operation.run()
    }

    private companion object {
        const val TAG = "tekit-daemon-managed-profile-delete"
    }
}
