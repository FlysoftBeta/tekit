package app.tekit.daemon.system

import app.tekit.daemon.DaemonRuntime
import app.tekit.protocol.Handlers
import app.tekit.protocol.Methods
import app.tekit.protocol.VpnRestoreFailure
import app.tekit.protocol.VpnRestoreResult

/**
 * The `vpn.restore` op: one-shot cleanup after the App turns the desired VPN off. It is not part
 * of the ensure loop; running it twice is idempotent. It always clears the main user's VPN state
 * through the main-scope settings, package service and App UID.
 */
internal class VpnRestoreHandlers(private val runtime: DaemonRuntime) {
    fun register(handlers: Handlers) = with(handlers) {
        on(Methods.VpnRestore) {
            val main = runtime.mainScope
            val items = VpnRestore(
                settings = main.settings,
                appOps = runtime.appOps,
                packages = main.packages,
                appUid = main.appUid,
            ).run()
            VpnRestoreResult(failures = items.map { VpnRestoreFailure(it.error) })
        }
    }
}
