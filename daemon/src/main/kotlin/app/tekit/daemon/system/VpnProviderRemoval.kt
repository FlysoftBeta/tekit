package app.tekit.daemon.system

import app.tekit.daemon.ensure.EnsureTargets
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException

/** Refuses to remove the selected provider because Android can clear its VPN policy on uninstall. */
internal fun SettingsStore.requireVpnProviderRemovable(packageName: String) {
    if (secure(EnsureTargets.ALWAYS_ON_VPN_APP) == packageName) {
        throw RpcException(
            ErrorCode.UNAVAILABLE,
            "$packageName supplies the main profile's always-on VPN; change the policy through Android",
        )
    }
}
