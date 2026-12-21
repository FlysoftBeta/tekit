package app.tekit.daemon

import android.os.Process
import android.util.Log
import app.tekit.protocol.DaemonState
import app.tekit.protocol.DaemonStatus
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Handlers
import app.tekit.protocol.HelloResult
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe

/** Reports the current Daemon process and its Primary attachment. */
internal fun Handlers.registerDaemonQueries(
    state: () -> DaemonState,
    session: () -> DaemonCaller?,
    cgroupDetached: () -> Boolean,
    lastError: () -> String?,
) {
    on(Methods.SystemHello) {
        HelloResult(
            daemonVersion = DaemonVersion.productVersion,
            pid = Process.myPid(),
            uid = Process.myUid(),
            state = state(),
        )
    }
    on(Methods.SystemStatus) {
        val attachedPrimary = session()
        DaemonStatus(
            pid = Process.myPid(),
            uid = Process.myUid(),
            state = state(),
            daemonVersion = DaemonVersion.productVersion,
            appUid = attachedPrimary?.appUid ?: -1,
            appConnected = attachedPrimary != null,
            cgroupDetached = cgroupDetached(),
            lastError = lastError(),
        )
    }
}

/** Handles deliberate Daemon stops and restarts. */
internal class CoreHandlers(private val runtime: DaemonRuntime) {
    fun register(handlers: Handlers) = with(handlers) {
        on(Methods.SystemStop) {
            suppressAutoActivation()
            runtime.scheduleShutdown()
        }
        on(Methods.SystemRestart) {
            val sourceDir = runtime.primarySession?.sourceDir
            if (sourceDir.isNullOrBlank()) {
                throw RpcException(
                    ErrorCode.BAD_REQUEST,
                    "system.restart requires an attached Primary with an APK path",
                )
            }
            // The dispatcher's exclusive gate holds the instance for this method. This instance
            // exits only after the child asked for the lock; a failed restart keeps it serving and
            // is reported as INTERNAL because the reply has not left yet.
            if (!runtime.restartFrom(sourceDir)) {
                throw RpcException(
                    ErrorCode.INTERNAL,
                    runtime.lastError ?: "the daemon restart failed",
                )
            }
            runtime.scheduleShutdown()
        }
    }

    /**
     * Records the current boot count that suppresses companion auto activation after this
     * deliberate stop. A settings failure is logged and does not block the stop.
     */
    private fun suppressAutoActivation() {
        try {
            val bootCount = runtime.mainScope.settings.global(BOOT_COUNT_KEY)
            if (bootCount == null) {
                Log.w(TAG, "could not record the auto activation suppression: boot count is unset")
                return
            }
            runtime.mainScope.settings.putGlobal(Endpoints.AUTO_ACTIVATION_SUPPRESSION_KEY, bootCount)
        } catch (failure: Throwable) {
            Log.w(
                TAG,
                "could not record the auto activation suppression: ${failure.describe()}",
                failure,
            )
        }
    }

    private companion object {
        const val TAG = "tekit-daemon-core"

        /** `Settings.Global.BOOT_COUNT`. */
        const val BOOT_COUNT_KEY = "boot_count"
    }
}
