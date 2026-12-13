package app.tekit

import app.tekit.rewriter.LocalPolicy
import app.tekit.state.AppState
import app.tekit.vpn.VpnConfig

/**
 * The immutable VPN snapshot for [state] and the packages whose install the daemon may still be
 * running. The App publishes it; the VPN never reads App files.
 *
 * The local-admin window belongs to the VPN service ([app.tekit.vpn.LocalAdminController]), so
 * [VpnConfig.localAdmin] stays off here.
 */
internal fun vpnConfigOf(state: AppState, pendingInstalls: Set<String>): VpnConfig {
    val config = state.config
    return VpnConfig(
        findProcess = config.findProcess,
        blockTelemetry = config.blockTelemetry,
        useLocalPolicy = config.useLocalPolicy,
        localPolicy = LocalPolicy(
            teaManage = config.localPolicy.teaManage,
            userStrategy = config.localPolicy.userStrategy,
            devStrategy = config.localPolicy.devStrategy,
            wobSite = config.localPolicy.wobSite,
            appSite = config.localPolicy.appSite,
        ),
        hiddenPackages = state.managedApps + pendingInstalls,
        managedApps = state.managedApps,
        pendingInstalls = pendingInstalls,
        localAdmin = false,
    )
}
