package app.tekit

import android.content.Context
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import app.tekit.protocol.Endpoints

enum class RuntimeRole {
    PRIMARY,
    COMPANION,
    UNSUPPORTED,
}

internal object RoleResolver {
    fun resolve(
        context: Context,
        primaryAllowed: () -> Boolean,
        companionAllowed: () -> Boolean,
    ): RuntimeRole = resolve(
        currentUserId(),
        { sharesMainUserProfileGroup(context) },
        primaryAllowed,
        companionAllowed,
    )

    fun resolve(
        currentUserId: Int,
        sharesMainUserProfileGroup: () -> Boolean,
        primaryAllowed: () -> Boolean,
        companionAllowed: () -> Boolean,
    ): RuntimeRole {
        if (currentUserId == Endpoints.USER_ID) {
            return if (verifyManagementAuthority(companionAllowed)) RuntimeRole.COMPANION else RuntimeRole.UNSUPPORTED
        }
        val allowed = verifyManagementAuthority { sharesMainUserProfileGroup() && primaryAllowed() }
        return if (allowed) RuntimeRole.PRIMARY else RuntimeRole.UNSUPPORTED
    }
}

internal fun sharesMainUserProfileGroup(context: Context): Boolean {
    val profiles = context.getSystemService(UserManager::class.java)?.userProfiles ?: return false
    val mainUser = UserHandle.getUserHandleForUid(Endpoints.USER_ID * Endpoints.USER_ID_RANGE)
    return Process.myUserHandle() in profiles && mainUser in profiles
}

internal inline fun verifyManagementAuthority(verify: () -> Boolean): Boolean =
    try {
        verify()
    } catch (_: RuntimeException) {
        // An unavailable Android query cannot grant access.
        false
    }
