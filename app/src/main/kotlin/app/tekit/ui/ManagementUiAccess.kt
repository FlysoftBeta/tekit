package app.tekit.ui

import app.tekit.protocol.Endpoints
import app.tekit.verifyManagementAuthority

internal enum class ManagementUiAccess {
    ALLOWED,
    REINSTALL_PRIMARY,
    REINSTALL_COMPANION,
    CLOSE,
}

internal enum class ProductUiEntry {
    LAUNCHER,
    PRIMARY,
    DOCK,
    COMPANION_VPN,
    STATUS_SHARING,
    STATUS_SHARING_RECEIVER;

    fun access(userId: Int, allowed: () -> Boolean): ManagementUiAccess {
        val mainUser = userId == Endpoints.USER_ID
        if (!verifyManagementAuthority(allowed)) {
            return if (mainUser) ManagementUiAccess.REINSTALL_COMPANION else ManagementUiAccess.REINSTALL_PRIMARY
        }
        val wrongUser = if (mainUser) this == PRIMARY else this == COMPANION_VPN || this == STATUS_SHARING_RECEIVER
        return if (wrongUser) ManagementUiAccess.CLOSE else ManagementUiAccess.ALLOWED
    }
}
