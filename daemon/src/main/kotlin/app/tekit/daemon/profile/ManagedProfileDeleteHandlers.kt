package app.tekit.daemon.profile

import android.util.Log
import app.tekit.daemon.DaemonRuntime
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Handlers
import app.tekit.protocol.ManagedProfileDeleteResult
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * `managedProfile.delete`: deletes a managed profile of the main user and clears the marker that
 * names it.
 *
 * The primary session calls it. A daemon targeting a managed profile deletes that target and
 * exits after the reply, because the system removes the managed Primary App together with the
 * profile. A daemon targeting the main user resolves the profile from the global marker, deletes
 * it when the marker names a managed profile, and stays serving. The marker is cleared when it
 * names the deleted profile or is stale. The marker is `Settings.Global`, read and written through
 * the main user's settings provider because the managed user may already be gone after the
 * deletion. The main-user Companion App and its app.tekit MDM row and install-whitelist entry are
 * not touched.
 *
 * Preflight failures, such as an unreadable profile list or a missing system deletion method, are
 * returned in the result. A deletion that fails after the reply is recorded in `system.status` and
 * logcat, and the daemon stays serving so the App can report the failure.
 */
internal class ManagedProfileDeleteHandlers(private val runtime: DaemonRuntime) {
    fun register(handlers: Handlers) = with(handlers) {
        on(Methods.ManagedProfileDelete) { delete() }
    }

    private fun delete(): ManagedProfileDeleteResult {
        if (runtime.session == null) {
            throw RpcException(ErrorCode.UNAVAILABLE, "the App is not attached")
        }
        val operation = ManagedProfileDelete(
            targetUserId = runtime.targetUserId,
            devices = ProfileDevices(runtime.system),
            readMarker = { runtime.mainSettings.global(Endpoints.MANAGED_PROFILE_USER_KEY) },
            writeMarker = { value ->
                runtime.mainSettings.putGlobal(Endpoints.MANAGED_PROFILE_USER_KEY, value)
            },
            scheduleAfterReply = { task ->
                runtime.scope.launch {
                    delay(PROFILE_DELETE_DELAY_MS)
                    task()
                }
            },
            shutdown = { runtime.shutdown() },
            recordError = { message ->
                runtime.recordError(message)
                Log.e(TAG, message)
            },
            log = { message -> Log.i(TAG, message) },
        )
        return operation.run()
    }

    private companion object {
        const val TAG = "tekit-daemon-managed-profile-delete"
        const val PROFILE_DELETE_DELAY_MS = 1_000L
    }
}
