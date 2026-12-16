package app.tekit.daemon.ensure

import app.tekit.daemon.DaemonRuntime
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Handlers
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException

/**
 * The ensure methods the App drives: push the policy, read the snapshot, repair now.
 *
 * The handlers do not take the lifecycle's exclusive mode themselves: the dispatcher's gate covers
 * `system.policy` and `system.repair` like every other mutating method, and the engine's pass lock
 * serializes the passes either way. `system.permissions` only reads the snapshot.
 *
 * The daemon serving the main user runs the target-user engine; a daemon targeting another user
 * runs the engine for the main user's policy. The selected engine is absent until the primary App
 * has attached.
 */
internal class EnsureHandlers(private val runtime: DaemonRuntime) {
    fun register(handlers: Handlers) = with(handlers) {
        on(Methods.SystemPolicy) { policy ->
            engine().apply(policy)
            // A daemon targeting another user defers the main-user engine loop until the Primary
            // sends its first policy, so the default policy cannot briefly disable USB debugging
            // before the App's own policy arrives.
            runtime.startMainEnsureEngine()
        }
        on(Methods.SystemPermissions) { engine().snapshot() }
        on(Methods.SystemRepair) { engine().repair() }
    }

    private fun engine(): EnsureEngine =
        selectEnsureEngine(runtime.targetUserId, runtime.ensureEngine, runtime.mainEnsureEngine)
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "the ensure engine is not running")
}
