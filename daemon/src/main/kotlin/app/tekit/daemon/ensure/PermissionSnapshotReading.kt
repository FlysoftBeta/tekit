package app.tekit.daemon.ensure

import app.tekit.daemon.system.ListCodec
import app.tekit.protocol.Endpoints
import app.tekit.protocol.PermissionSnapshot

internal fun isAccessibilityEnabled(services: String?, enabled: String?): Boolean =
    Endpoints.ACCESSIBILITY_COMPONENT in ListCodec.values(services, ':') && enabled == "1"

internal fun readPermissionSnapshot(
    companionPresent: Boolean,
    readSecure: (String) -> String?,
): PermissionSnapshot = PermissionSnapshot(
    accessibility = companionPresent && isAccessibilityEnabled(
        readSecure(EnsureTargets.ACCESSIBILITY_SERVICES),
        readSecure(EnsureTargets.ACCESSIBILITY_ENABLED),
    ),
)
