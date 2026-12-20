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
        primaryAllowed: () -> Boolean,
        companionAllowed: () -> Boolean,
    ): RuntimeRole = if (currentUserId == Endpoints.USER_ID) {
        if (companionAllowed()) RuntimeRole.COMPANION else RuntimeRole.UNSUPPORTED
    } else {
        if (primaryAllowed()) RuntimeRole.PRIMARY else RuntimeRole.UNSUPPORTED
    }
}
