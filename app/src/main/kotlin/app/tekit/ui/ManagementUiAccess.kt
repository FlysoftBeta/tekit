package app.tekit.ui

import app.tekit.RuntimeRole

internal enum class ManagementUiAccess {
    ALLOWED,
    REINSTALL_PRIMARY,
    REINSTALL_COMPANION,
    CLOSE,
}

internal enum class ProductUiEntry {
    PRIMARY,
    DOCK,
    COMPANION_VPN,
    STATUS_SHARING,
    STATUS_SHARING_RECEIVER;

    val checksSharingAuthority: Boolean get() = this == STATUS_SHARING || this == STATUS_SHARING_RECEIVER

    fun access(
        role: RuntimeRole,
        primaryAllowed: () -> Boolean,
        mainUserAllowed: () -> Boolean,
    ): ManagementUiAccess = when (role) {
        RuntimeRole.PRIMARY -> when {
            !primaryAllowed() -> ManagementUiAccess.REINSTALL_PRIMARY
            this == COMPANION_VPN || this == STATUS_SHARING_RECEIVER -> ManagementUiAccess.CLOSE
            else -> ManagementUiAccess.ALLOWED
        }
        RuntimeRole.COMPANION -> when {
            !mainUserAllowed() -> ManagementUiAccess.REINSTALL_COMPANION
            this == PRIMARY -> ManagementUiAccess.CLOSE
            else -> ManagementUiAccess.ALLOWED
        }
        RuntimeRole.UNSUPPORTED -> ManagementUiAccess.REINSTALL_PRIMARY
    }

    /** A Primary sharing role includes the current work profile management check. */
    fun sharingAccess(sharingRole: RuntimeRole, mainUserAllowed: () -> Boolean): ManagementUiAccess =
        access(sharingRole, primaryAllowed = { true }, mainUserAllowed = mainUserAllowed)
}
