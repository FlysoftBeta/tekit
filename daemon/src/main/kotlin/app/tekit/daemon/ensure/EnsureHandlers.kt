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
 * The three methods are main-scoped (Phase 3B): the target check runs before the engine lookup, so a
 * daemon targeting a managed profile answers PERMISSION_DENIED while it has no ensure engine.
 */
internal class EnsureHandlers(private val runtime: DaemonRuntime) {
    fun register(handlers: Handlers) = with(handlers) {
        on(Methods.SystemPolicy) { policy ->
            runtime.requireMainTarget(Methods.SystemPolicy.name)
            engine().apply(policy)
        }
        on(Methods.SystemPermissions) {
            runtime.requireMainTarget(Methods.SystemPermissions.name)
            engine().snapshot()
        }
        on(Methods.SystemRepair) {
            runtime.requireMainTarget(Methods.SystemRepair.name)
            engine().repair()
        }
    }

    private fun engine(): EnsureEngine = runtime.ensureEngine
        ?: throw RpcException(ErrorCode.UNAVAILABLE, "the ensure engine is not running")
}
