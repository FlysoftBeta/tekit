package app.tekit.daemon

/** The attached App session a daemon call belongs to. */
internal enum class CallerRole {
    /** The App in the daemon target user; it keeps every method. */
    PRIMARY,

    /** The main-user App attached as the companion; it may call only [CompanionMethods]. */
    COMPANION,
}

/**
 * Resolves a caller UID to the primary or companion App session and decides whether that role may
 * call a generic method.
 *
 * A UID that matches neither attached session, or matches both, has no role and is refused. The
 * companion is restricted by [CompanionMethods]; the primary keeps every generic method except the
 * companion-only operations. The typed binder methods check their roles through the companion TUN
 * and connection-owner rules below.
 */
internal object SessionAccess {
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

    fun allows(role: CallerRole, method: String): Boolean = when (role) {
        CallerRole.PRIMARY -> !CompanionMethods.isCompanionOnly(method)
        CallerRole.COMPANION -> CompanionMethods.allows(method)
    }

    /** Only the companion session offers the primary user's TUN. */
    fun allowsCompanionTunOffer(role: CallerRole?): Boolean = role == CallerRole.COMPANION

    /** Only the primary session takes a duplicate of the held TUN. */
    fun allowsCompanionTunTake(role: CallerRole?): Boolean = role == CallerRole.PRIMARY

    /** Either attached session withdraws the held TUN. */
    fun allowsCompanionTunWithdraw(role: CallerRole?): Boolean =
        role == CallerRole.PRIMARY || role == CallerRole.COMPANION

    /** The primary session queries connection owners while a main-user companion is attached. */
    fun allowsCompanionOwnerLookup(role: CallerRole?, companionAttached: Boolean): Boolean =
        role == CallerRole.PRIMARY && companionAttached
}
