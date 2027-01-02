package app.tekit.daemon.policy

import app.tekit.daemon.DaemonRuntime
import app.tekit.daemon.daemonCall
import app.tekit.daemon.system.SprdStartup
import app.tekit.protocol.Handlers
import app.tekit.protocol.Methods

/**
 * Policy, permission repair and read-only startup diagnostics used by the App.
 *
 * The dispatcher supplies the lifecycle write permit for policy updates and repairs.
 * `system.permissions` and `system.sprdStartup` read the current device state.
 */
internal class DevicePolicyHandlers(private val runtime: DaemonRuntime) {
    fun register(handlers: Handlers) = with(handlers) {
        on(Methods.SystemPolicy) { policy ->
            runtime.policyReconciler.apply(daemonCall(), policy)
        }
        on(Methods.SystemPolicyV2) { update ->
            runtime.policyReconciler.apply(daemonCall(), update.policy, update.autoStopOemComponents, update.managedApps)
        }
        on(Methods.SystemPermissions) { runtime.policyReconciler.snapshot() }
        on(Methods.SystemRepair) { runtime.policyReconciler.repair(daemonCall()) }
        on(Methods.SystemSprdStartup) { SprdStartup.status() }
    }
}
