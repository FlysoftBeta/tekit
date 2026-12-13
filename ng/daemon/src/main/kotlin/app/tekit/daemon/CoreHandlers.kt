package app.tekit.daemon

import android.os.Process
import app.tekit.protocol.DaemonStatus
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Handlers
import app.tekit.protocol.HelloResult
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException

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
                daemonVersionCode = runtime.session?.versionCode ?: 0,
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
                daemonVersionCode = session?.versionCode ?: 0,
                appUid = session?.appUid ?: -1,
                appConnected = session != null,
                // Self registration belongs to the MDM component; it is not wired in this foundation.
                selfRegistered = false,
                cgroupDetached = runtime.cgroupDetached,
                lastError = runtime.lastError,
            )
        }
        on(Methods.SystemStop) {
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
            runtime.scheduleRestartFromCurrentApk()
        }
    }
}
