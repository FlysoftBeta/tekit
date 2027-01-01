package app.tekit.daemon.ensure

import app.tekit.bridge.SprdStartupSettings
import app.tekit.daemon.DaemonRuntime
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Handlers
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.SprdStartupStatus

/**
 * Policy, permission repair and read-only startup diagnostics used by the App.
 *
 * The handlers do not take the lifecycle's exclusive mode themselves: the dispatcher's gate covers
 * `system.policy` and `system.repair` like every other mutating method, and the engine's pass lock
 * serializes the passes either way. `system.permissions` only reads the snapshot.
 */
internal class EnsureHandlers(private val runtime: DaemonRuntime) {
    fun register(handlers: Handlers) = with(handlers) {
        on(Methods.SystemPolicy) { policy ->
            engine().apply(policy)
        }
        on(Methods.SystemPolicyV2) { update ->
            engine().apply(update.policy, update.autoStopOemComponents)
        }
        on(Methods.SystemPermissions) { engine().snapshot() }
        on(Methods.SystemRepair) { engine().repair() }
        on(Methods.SystemSprdStartup) { readSprdStartup() }
    }

    private fun readSprdStartup(): SprdStartupStatus {
        val settings = if (SprdStartupSettings.supported) {
            runCatching { SprdStartupSettings.connect() }.getOrNull()
        } else {
            null
        }
        fun allowed(rule: SprdStartupSettings.Rule): Boolean? =
            runCatching { settings?.isAllowlisted(Endpoints.APP_PACKAGE, rule) }.getOrNull()

        return SprdStartupStatus(
            autoLaunch = allowed(SprdStartupSettings.Rule.AUTO_LAUNCH),
            secondaryLaunch = allowed(SprdStartupSettings.Rule.SECONDARY_LAUNCH),
            lockscreenCleanupExempt = allowed(SprdStartupSettings.Rule.LOCKSCREEN_CLEANUP),
        )
    }

    private fun engine(): EnsureEngine = runtime.ensureEngine
        ?: throw RpcException(ErrorCode.UNAVAILABLE, "the ensure engine is not running")
}
