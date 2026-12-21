package app.tekit.daemon

import app.tekit.protocol.Methods

/** The identity of an attachment and the UID authorized to use it. */
internal interface DaemonCaller {
    val appUid: Int
}

/** The attached App session a daemon call belongs to. */
internal enum class CallerRole {
    /** The App in the Daemon target user; it cannot set Main User's live VPN policy. */
    PRIMARY,

    /** The main-user App attached as the companion; it may call only [CompanionMethods]. */
    COMPANION,
}

/**
 * Resolves a caller UID to the primary or companion App session and decides whether that role may
 * call a generic method.
 *
 * A UID that matches neither attached session, or matches both, has no role and is refused. The
 * Companion is restricted by [CompanionMethods]. The dispatcher looks up the method for each
 * authorized call. Typed Binder methods check their roles directly.
 */
internal object SessionAccess {
    class Caller(val role: CallerRole, val attachment: DaemonCaller)

    fun caller(callerUid: Int, primary: DaemonCaller?, companion: DaemonCaller?): Caller? {
        val role = role(callerUid, primary?.appUid, companion?.appUid) ?: return null
        val attachment = when (role) {
            CallerRole.PRIMARY -> primary
            CallerRole.COMPANION -> companion
        }
        return attachment?.let { Caller(role, it) }
    }

    fun role(callerUid: Int, primaryAppUid: Int?, companionAppUid: Int?): CallerRole? {
        val primary = primaryAppUid != null && callerUid == primaryAppUid
        val companion = companionAppUid != null && callerUid == companionAppUid
        return when {
            primary && companion -> null
            primary -> CallerRole.PRIMARY
            companion -> CallerRole.COMPANION
            else -> null
        }
    }

    fun allows(role: CallerRole, method: String): Boolean =
        when (role) {
            CallerRole.PRIMARY -> method != Methods.MainUserVpnPolicy.name
            CallerRole.COMPANION -> CompanionMethods.allows(method)
        }
}
