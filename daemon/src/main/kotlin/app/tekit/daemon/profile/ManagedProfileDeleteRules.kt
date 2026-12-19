package app.tekit.daemon.profile

/** What `managedProfile.delete` should do with the target profile. */
internal enum class ManagedProfileDeleteAction {
    DELETE,
    CHECK_ABSENCE,
    REFUSE,
}

/** The target to delete, or the reason it was refused. */
internal data class ManagedProfileDeletePlan(
    val action: ManagedProfileDeleteAction,
    val profileUserId: Int? = null,
    val reason: String? = null,
)

/**
 * The profile rules of `managedProfile.delete`, independent of Android types.
 *
 * The daemon target is always a managed profile. A valid target profile is deleted and its marker
 * is cleared when the marker names it; an already absent target is idempotent. A non-managed or
 * invalid target is refused. The marker is cleared only when it names the target profile.
 */
internal object ManagedProfileDeleteRules {
    fun decide(
        targetUserId: Int,
        parentProfiles: List<ProfileUser>,
    ): ManagedProfileDeletePlan {
        if (!ProfileSetupRules.isValidUserId(targetUserId)) {
            return ManagedProfileDeletePlan(
                ManagedProfileDeleteAction.REFUSE,
                reason = "user $targetUserId is not a valid profile user",
            )
        }
        val profile = parentProfiles.firstOrNull { it.userId == targetUserId }
        if (profile == null) {
            return ManagedProfileDeletePlan(ManagedProfileDeleteAction.CHECK_ABSENCE)
        }
        if (!profile.managed) {
            return ManagedProfileDeletePlan(
                ManagedProfileDeleteAction.REFUSE,
                reason = "user $targetUserId is not a managed profile",
            )
        }
        return ManagedProfileDeletePlan(
            action = ManagedProfileDeleteAction.DELETE,
            profileUserId = targetUserId,
        )
    }

    /** True when the stored marker parses to [targetUserId]. */
    fun markerNames(marker: String?, targetUserId: Int): Boolean =
        ProfileSetupRules.parseMarker(marker) == targetUserId
}
