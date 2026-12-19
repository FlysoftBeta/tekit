package app.tekit

import app.tekit.protocol.Endpoints

enum class RuntimeRole {
    PRIMARY,
    COMPANION,
    UNSUPPORTED,
}

internal object RoleResolver {
    fun resolve(
        currentUserId: Int,
        sharesMainUserProfileGroup: () -> Boolean,
        primaryAllowed: () -> Boolean,
    ): RuntimeRole = when {
        currentUserId == Endpoints.USER_ID -> RuntimeRole.COMPANION
        verifyManagementAuthority { sharesMainUserProfileGroup() && primaryAllowed() } -> RuntimeRole.PRIMARY
        else -> RuntimeRole.UNSUPPORTED
    }
}
