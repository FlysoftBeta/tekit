package app.tekit.daemon.ensure

import app.tekit.daemon.DaemonRuntime
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Handlers
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException

/**
 * The ensure methods the App drives: push the policy, read the snapshot, repair now.
 *
 * The main Companion installation state gates the writes: before it is installed `system.policy`
 * only records the policy and `system.repair` only reads the snapshot. Once the install exists the
 * normal ensure applies the policy, and after `companion.remove` removes it a policy push records
 * without restarting the loop. The gate is derived from the main package service on every call, so
 * no persistent state is kept.
 *
 * The handlers do not take the lifecycle's exclusive mode themselves: the dispatcher's gate covers
 * `system.policy` and `system.repair` like every other mutating method, and the engine's pass lock
 * serializes the passes either way. `system.permissions` only reads the snapshot.
 *
 * Every daemon serves the main user's policy through one main-scope engine. The engine exists once
 * the managed target App has attached, but its loop starts only after the Primary sends its first
 * `system.policy` and the main Companion is installed; no pass applies a default policy before
 * that.
 */
internal class EnsureHandlers(private val runtime: DaemonRuntime) {
    fun register(handlers: Handlers) = with(handlers) {
        on(Methods.SystemPolicy) { policy ->
            val engine = engine()
            if (runtime.mainScope.mainCompanionInstalled) {
                engine.apply(policy)
                runtime.mainScope.startEnsure(runtime.scope)
            } else {
                engine.record(policy)
            }
        }
        on(Methods.SystemPermissions) { engine().snapshot() }
        on(Methods.SystemRepair) {
            val engine = engine()
            if (runtime.mainScope.mainCompanionInstalled) {
                engine.repair()
            } else {
                engine.snapshot()
            }
        }
    }

    private fun engine(): EnsureEngine =
        runtime.mainScope.ensureEngine
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "the ensure engine is not running")
}
