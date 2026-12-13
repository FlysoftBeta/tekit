package app.tekit.daemon.system

import app.tekit.daemon.DaemonRuntime
import app.tekit.protocol.Handlers
import app.tekit.protocol.Methods
import app.tekit.protocol.VpnRestoreResult

/**
 * The `vpn.restore` op: one-shot cleanup after the App turns the desired VPN off. It is not part
 * of the ensure loop; running it twice is idempotent.
 */
internal class VpnRestoreHandlers(private val runtime: DaemonRuntime) {
    fun register(handlers: Handlers) = with(handlers) {
        on(Methods.VpnRestore) {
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
