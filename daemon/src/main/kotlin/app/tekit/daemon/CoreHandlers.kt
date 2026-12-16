package app.tekit.daemon

import android.os.Process
import android.util.Log
import app.tekit.protocol.DaemonStatus
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Handlers
import app.tekit.protocol.HelloResult
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe

/**
 * The stable lifecycle methods. Other daemon components register their own methods through
 * [Handlers]; this class only owns `system.hello`, `system.status`, `system.stop` and
 * `system.restart`.
 */
internal class CoreHandlers(private val runtime: DaemonRuntime) {
    fun register(handlers: Handlers) = with(handlers) {
        on(Methods.SystemHello) {
            HelloResult(
                protocolVersion = Endpoints.PROTOCOL_VERSION,
                daemonVersionCode = DaemonVersion.code,
                pid = Process.myPid(),
                uid = Process.myUid(),
                state = runtime.lifecycle.state,
            )
        }
        on(Methods.SystemStatus) {
            val session = runtime.session
            DaemonStatus(
                protocolVersion = Endpoints.PROTOCOL_VERSION,
                pid = Process.myPid(),
                uid = Process.myUid(),
                state = runtime.lifecycle.state,
                daemonVersionCode = DaemonVersion.code,
                appUid = session?.appUid ?: -1,
                appConnected = session != null,
                selfRegistered = runtime.selfRegistered,
                cgroupDetached = runtime.cgroupDetached,
                lastError = runtime.lastError,
            )
        }
        on(Methods.SystemStop) {
            suppressAutoActivation()
            runtime.scheduleShutdown()
        }
        on(Methods.SystemRestart) {
            val session = runtime.session
            if (session == null || session.sourceDir.isBlank()) {
                throw RpcException(
                    ErrorCode.BAD_REQUEST,
                    "there is no attached App APK to restart the daemon from",
                )
            }
            // The dispatcher's exclusive gate holds the instance for this method. This instance
            // exits only after the child asked for the lock; a failed restart keeps it serving and
            // is reported as INTERNAL because the reply has not left yet.
            if (!runtime.restartFrom(session.sourceDir)) {
                throw RpcException(
                    ErrorCode.INTERNAL,
                    runtime.lastError ?: "the daemon restart failed",
                )
            }
            runtime.scheduleExitAfterReply()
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
