package app.tekit.daemon.system

import app.tekit.daemon.DaemonRuntime
import app.tekit.protocol.Handlers
import app.tekit.protocol.Methods
import app.tekit.protocol.VpnRestoreResult

/**
 * The `vpn.restore` op: one-shot cleanup after the App turns the desired VPN off. It is not part
 * of the ensure loop; running it twice is idempotent. The op writes the main user's VPN state, so
 * it is main-scoped (Phase 3B).
 */
internal class VpnRestoreHandlers(private val runtime: DaemonRuntime) {
    fun register(handlers: Handlers) = with(handlers) {
        on(Methods.VpnRestore) {
            runtime.requireMainTarget(Methods.VpnRestore.name)
            VpnRestoreResult(
                failures = VpnRestore(
                    settings = runtime.settings,
                    appOps = runtime.appOps,
                    packages = runtime.packages,
                    appUid = runtime.session?.appUid,
                ).run(),
            )
        }
    }
}
