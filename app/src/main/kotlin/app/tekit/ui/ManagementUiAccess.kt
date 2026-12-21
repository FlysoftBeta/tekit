package app.tekit.ui

import app.tekit.RuntimeRole
import app.tekit.verifyManagementAuthority

internal enum class ManagementUiAccess {
    ALLOWED,
    REINSTALL,
    CLOSE,
}

internal fun managementUiAccess(
    requiredRole: RuntimeRole?,
    processRole: RuntimeRole,
    resolveLiveRole: () -> RuntimeRole,
): ManagementUiAccess {
    val authorized = verifyManagementAuthority {
        val liveRole = resolveLiveRole()
        liveRole != RuntimeRole.UNSUPPORTED && liveRole == processRole
    }
    return when {
        !authorized -> ManagementUiAccess.REINSTALL
        requiredRole != null && requiredRole != processRole -> ManagementUiAccess.CLOSE
        else -> ManagementUiAccess.ALLOWED
    }
}
