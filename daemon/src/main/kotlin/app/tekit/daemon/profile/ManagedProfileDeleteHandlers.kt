package app.tekit.daemon.profile

import android.os.SystemClock
import android.util.Log
import app.tekit.daemon.DaemonRuntime
import app.tekit.daemon.DaemonTarget
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Handlers
import app.tekit.protocol.ManagedProfileDeleteResult
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * `managedProfile.delete`: deletes the daemon's managed profile and clears the main-user values
 * that name it or mirror its App.
 *
 * The primary session calls it. The daemon target is always a managed profile, so the target
 * profile is deleted and the daemon exits after the reply once the deletion is confirmed, because
 * the system removes the managed Primary App together with the profile. An already absent profile
 * is idempotent. The marker is cleared when it names the deleted profile; the main-user
 * auto-activation mirror is cleared once the profile is confirmed absent. The main-user ensure
 * engine is stopped before that cleanup, so it cannot write the mirror from the last policy. Both
 * values are `Settings.Global`, read and written through the main user's settings provider because
 * the managed user may already be gone after the deletion. The main-user Companion App and its
 * app.tekit MDM row and install-whitelist entry are not touched.
 *
 * Preflight failures, such as an unreadable profile list or a missing system deletion method, are
 * returned in the result. A deletion that fails after the reply is recorded in `system.status` and
 * logcat, and the daemon stays serving so the App can report the failure. The system deletion can
 * return before the profile disappears from the list, so the result is confirmed over a bounded
 * window of delayed rechecks.
 */
internal class ManagedProfileDeleteHandlers(private val runtime: DaemonRuntime) {
    fun register(handlers: Handlers) = with(handlers) {
        on(Methods.ManagedProfileDelete) { delete() }
    }

    private fun delete(): ManagedProfileDeleteResult {
        runtime.session ?: throw RpcException(ErrorCode.UNAVAILABLE, "the App is not attached")
        if (!DaemonTarget.isValid(runtime.targetUserId)) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "managedProfile.delete requires a managed daemon target",
            )
        }
        val operation = ManagedProfileDelete(
            targetUserId = runtime.targetUserId,
            devices = ProfileDevices(runtime.system),
            readMarker = { runtime.mainScope.settings.global(Endpoints.MANAGED_PROFILE_USER_KEY) },
            writeMarker = { value ->
                runtime.mainScope.settings.putGlobal(Endpoints.MANAGED_PROFILE_USER_KEY, value)
            },
            readAutoActivation = {
                runtime.mainScope.settings.global(Endpoints.AUTO_ACTIVATION_ENABLED_KEY)
            },
            writeAutoActivation = { value ->
                runtime.mainScope.settings.putGlobal(Endpoints.AUTO_ACTIVATION_ENABLED_KEY, value)
            },
            stopMainEnsure = { runtime.mainScope.ensureEngine?.stop() },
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
            waitForDeletion = { SystemClock.sleep(PROFILE_DELETE_CONFIRM_INTERVAL_MS) },
        )
        return operation.run()
    }

    private companion object {
        const val TAG = "tekit-daemon-managed-profile-delete"
        const val PROFILE_DELETE_DELAY_MS = 1_000L
    }
}
