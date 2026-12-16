package app.tekit.daemon.system

import app.tekit.daemon.DaemonRuntime
import app.tekit.protocol.Endpoints
import app.tekit.protocol.Handlers
import app.tekit.protocol.Methods
import app.tekit.protocol.VpnRestoreResult

/**
 * The `vpn.restore` op: one-shot cleanup after the App turns the desired VPN off. It is not part
 * of the ensure loop; running it twice is idempotent. A daemon targeting the main user clears the
 * VPN state of its target user. A daemon targeting another user clears the main user's VPN state
 * through the main-user settings, package service and App UID.
 */
internal class VpnRestoreHandlers(private val runtime: DaemonRuntime) {
    fun register(handlers: Handlers) = with(handlers) {
        on(Methods.VpnRestore) {
            val scope = selectVpnRestoreScope(
                targetUserId = runtime.targetUserId,
                targetSettings = runtime.settings,
                targetPackages = runtime.packages,
                targetAppUid = runtime.session?.appUid,
                mainSettings = runtime.mainSettings,
                mainPackages = runtime.mainPackages,
                companionAppUid = runtime.companionSession?.appUid,
                mainAppUid = { packages -> packages.getPackageUid(Endpoints.APP_PACKAGE) },
            )
            VpnRestoreResult(
                failures = VpnRestore(
                    settings = scope.settings,
                    appOps = runtime.appOps,
                    packages = scope.packages,
                    appUid = scope.appUid,
                ).run(),
            )
        }
    }
}
