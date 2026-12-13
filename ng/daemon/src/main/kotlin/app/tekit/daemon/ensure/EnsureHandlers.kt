package app.tekit.daemon.ensure

import app.tekit.daemon.DaemonRuntime
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Handlers
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException

/**
 * The ensure methods the App drives: push the policy, read the four gates, repair now.
 *
 * None of them takes the lifecycle's exclusive mode: the engine's pass lock already serializes every
 * write, so an install or update may keep serving while a repair runs.
 */
internal class EnsureHandlers(private val runtime: DaemonRuntime) {
    fun register(handlers: Handlers) = with(handlers) {
        on(Methods.SystemPolicy) { policy ->
            engine().apply(policy)
        }
        on(Methods.SystemPermissions) { engine().snapshot() }
        on(Methods.SystemRepair) { engine().repair() }
    }

    private fun engine(): EnsureEngine = runtime.ensureEngine
        ?: throw RpcException(ErrorCode.UNAVAILABLE, "the ensure engine is not running")
}
