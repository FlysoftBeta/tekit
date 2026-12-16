package app.tekit.daemon.profile

/**
 * One user of a profile group as the pure rules see it. [managed], [enabled], [quietMode] and
 * [initialized] come from the `UserInfo.flags` bits the Android layer maps in [fromFlags].
 */
internal data class ProfileUser(
    val userId: Int,
    val managed: Boolean,
    val enabled: Boolean,
    val quietMode: Boolean,
    val initialized: Boolean,
) {
    companion object {
        /** `UserInfo.FLAG_INITIALIZED`. */
        const val FLAG_INITIALIZED = 0x00000010

        /** `UserInfo.FLAG_MANAGED_PROFILE`; the flag the system creates a managed profile with. */
        const val FLAG_MANAGED_PROFILE = 0x00000020

        /** `UserInfo.FLAG_DISABLED`. */
        const val FLAG_DISABLED = 0x00000040

        /** `UserInfo.FLAG_QUIET_MODE`. */
        const val FLAG_QUIET_MODE = 0x00000080

        fun fromFlags(userId: Int, flags: Int): ProfileUser = ProfileUser(
            userId = userId,
            managed = flags and FLAG_MANAGED_PROFILE != 0,
            enabled = flags and FLAG_DISABLED == 0,
            quietMode = flags and FLAG_QUIET_MODE != 0,
            initialized = flags and FLAG_INITIALIZED != 0,
        )
    }
}

/** What the daemon should do with the profile group of one parent user. */
internal enum class ProfileAction {
    CREATE,
    ADOPT,
    CONFLICT,
}

/**
 * The classification and the name of the rule behind a conflict. [canCreate] is the provisioning
 * capability the Android layer queried; it is carried through for the status reply and does not
 * change the classification: an absent profile is always reported as [ProfileAction.CREATE], and
 * the platform's creation result decides whether it can be created.
 */
internal data class ProfileDecision(
    val action: ProfileAction,
    val conflict: String?,
    val canCreate: Boolean,
)

/**
 * The managed-profile rules, independent of Android types.
 *
 * Inputs are the parent user id, every profile user of that parent (including the parent itself),
 * the profile owner lookup result and the provisioning capability. The managed user is chosen only
 * from users other than [parentUserId]; the owner result is never guessed: an unknown owner is a
 * conflict, not a missing owner. Disabled and quiet profiles are reported as conflicts and are
 * never adopted or enabled implicitly.
 */
internal object ProfileRules {
    const val CONFLICT_OWNER_PRESENT = "owner_present"
    const val CONFLICT_OWNER_UNKNOWN = "owner_unknown"
    const val CONFLICT_DISABLED = "disabled"
    const val CONFLICT_QUIET = "quiet"
    const val CONFLICT_MULTIPLE = "multiple"

    fun decide(
        parentUserId: Int,
        users: List<ProfileUser>,
        ownerKnown: Boolean,
        owner: String?,
        canCreate: Boolean,
    ): ProfileDecision {
        val managed = users.filter { it.managed && it.userId != parentUserId }
        if (managed.isEmpty()) {
            return ProfileDecision(ProfileAction.CREATE, null, canCreate)
        }
        if (managed.size > 1) {
            return ProfileDecision(ProfileAction.CONFLICT, CONFLICT_MULTIPLE, canCreate)
        }
        val profile = managed.single()
        val conflict = when {
            !ownerKnown -> CONFLICT_OWNER_UNKNOWN
            owner != null -> CONFLICT_OWNER_PRESENT
            !profile.enabled -> CONFLICT_DISABLED
            profile.quietMode -> CONFLICT_QUIET
            else -> null
        }
        return if (conflict == null) {
            ProfileDecision(ProfileAction.ADOPT, null, canCreate)
        } else {
            ProfileDecision(ProfileAction.CONFLICT, conflict, canCreate)
        }
    }
}
