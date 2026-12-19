package app.tekit.daemon.ensure

import app.tekit.daemon.system.ListCodec
import app.tekit.protocol.Endpoints
import app.tekit.protocol.PermissionSnapshot

internal fun isAccessibilityEnabled(services: String?, enabled: String?): Boolean =
    Endpoints.ACCESSIBILITY_COMPONENT in ListCodec.values(services, ':') && enabled == "1"

/**
 * Maps the raw settings and AppOps values to the four gates the App checks. The mapping is pure so
 * the meaning of each gate is testable without the provider or an Android runtime.
 */
internal fun permissionSnapshot(
    accessibilityServices: String?,
    accessibilityEnabled: String?,
    vpnAppOp: Boolean,
    alwaysOnVpnApp: String?,
    alwaysOnVpnLockdown: String?,
): PermissionSnapshot = PermissionSnapshot(
    accessibility = isAccessibilityEnabled(accessibilityServices, accessibilityEnabled),
    vpnAppOp = vpnAppOp,
    alwaysOnVpn = alwaysOnVpnApp == Endpoints.APP_PACKAGE,
    lockdown = alwaysOnVpnLockdown == "1",
)
