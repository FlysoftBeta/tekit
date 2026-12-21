package app.tekit.daemon.system

import app.tekit.daemon.ensure.EnsureTargets
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException

/** Refuses to remove the selected provider because Android can clear its VPN policy on uninstall. */
internal fun SettingsStore.requireVpnProviderRemovable(packageName: String) =
    requireVpnProviderRemovable(secure(EnsureTargets.ALWAYS_ON_VPN_APP), packageName)

internal fun requireVpnProviderRemovable(selectedPackage: String?, packageName: String) {
    if (selectedPackage == packageName) {
        throw RpcException(
            ErrorCode.UNAVAILABLE,
            "$packageName supplies Main User's always-on VPN. Change the policy through Android before continuing.",
        )
    }
}
