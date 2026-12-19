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

internal inline fun verifyManagementAuthority(verify: () -> Boolean): Boolean =
    try {
        verify()
    } catch (_: RuntimeException) {
        // An unavailable Android query cannot grant access.
        false
    }
