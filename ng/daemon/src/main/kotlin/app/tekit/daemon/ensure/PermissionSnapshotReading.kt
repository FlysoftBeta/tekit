package app.tekit.daemon.ensure

import app.tekit.daemon.system.ListCodec
import app.tekit.protocol.Endpoints
import app.tekit.protocol.PermissionSnapshot
import app.tekit.protocol.VpnRestoreFailure

/**
 * Maps the raw settings and AppOps values, and the policy's VPN state, to the snapshot the App
 * checks. The mapping is pure so the meaning of each gate is testable without the provider or an
 * Android runtime.
 */
internal fun permissionSnapshot(
    accessibilityServices: String?,
    accessibilityEnabled: String?,
    vpnAppOp: Boolean,
    alwaysOnVpnApp: String?,
    alwaysOnVpnLockdown: String?,
    vpnEnabled: Boolean = true,
    vpnRestoreFailures: List<VpnRestoreFailure> = emptyList(),
): PermissionSnapshot = PermissionSnapshot(
    accessibility = Endpoints.ACCESSIBILITY_COMPONENT in ListCodec.values(accessibilityServices, ':') &&
        accessibilityEnabled == "1",
    vpnAppOp = vpnAppOp,
    alwaysOnVpn = alwaysOnVpnApp == Endpoints.APP_PACKAGE,
    lockdown = alwaysOnVpnLockdown == "1",
    vpnEnabled = vpnEnabled,
    vpnRestoreFailures = vpnRestoreFailures,
)
