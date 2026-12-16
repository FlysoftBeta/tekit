package app.tekit.daemon.profile

import app.tekit.protocol.Endpoints

/** What `managedProfile.delete` should do with the resolved profile. */
internal enum class ManagedProfileDeleteAction {
    DELETE,
    ALREADY_ABSENT,
    REFUSE,
}

/**
 * The deletion plan. [profileUserId] is the managed profile to delete for [DELETE]; [clearMarker]
 * is true only when the global marker names the deleted profile or is stale for a main-user target;
 * [exitAfter] is true when the daemon targets the deleted profile itself. [reason] is set for
 * [REFUSE].
 */
internal data class ManagedProfileDeletePlan(
    val action: ManagedProfileDeleteAction,
    val profileUserId: Int? = null,
    val clearMarker: Boolean = false,
    val exitAfter: Boolean = false,
    val reason: String? = null,
)

/**
 * The profile rules of `managedProfile.delete`, independent of Android types.
 *
 * A daemon targeting a managed profile deletes that profile and exits after the reply; an already
 * absent target is idempotent. A daemon targeting the main user resolves the managed profile from
 * the global marker: a marker naming a managed profile of the main user selects that profile, and
 * any other marker state is an idempotent no-op that clears the stale marker. A main-user daemon
 * never exits. The marker is cleared only when it names the deleted profile or is stale.
 */
internal object ManagedProfileDeleteRules {
    fun decide(
        targetUserId: Int,
        parentProfiles: List<ProfileUser>,
        marker: String?,
    ): ManagedProfileDeletePlan {
        if (targetUserId == Endpoints.USER_ID) {
            return decideMainTarget(parentProfiles, marker)
        }
        if (!ProfileSetupRules.isValidUserId(targetUserId)) {
            return ManagedProfileDeletePlan(
                ManagedProfileDeleteAction.REFUSE,
                reason = "user $targetUserId is not a valid profile user",
            )
        }
        val markerMatches = markerNames(marker, targetUserId)
        val profile = parentProfiles.firstOrNull { it.userId == targetUserId }
        if (profile == null) {
            return ManagedProfileDeletePlan(
                action = ManagedProfileDeleteAction.ALREADY_ABSENT,
                clearMarker = markerMatches,
                exitAfter = true,
            )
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
            clearMarker = markerMatches,
            exitAfter = true,
        )
    }

    private fun decideMainTarget(
        parentProfiles: List<ProfileUser>,
        marker: String?,
    ): ManagedProfileDeletePlan {
        val markerId = ProfileSetupRules.parseMarker(marker)
        val profile = markerId?.let { id ->
            parentProfiles.firstOrNull { it.userId == id && it.managed }
        }
        if (profile != null) {
            return ManagedProfileDeletePlan(
                action = ManagedProfileDeleteAction.DELETE,
                profileUserId = profile.userId,
                clearMarker = true,
            )
        }
        return ManagedProfileDeletePlan(
            action = ManagedProfileDeleteAction.ALREADY_ABSENT,
            clearMarker = marker != null,
        )
    }

    /** True when the stored marker parses to [targetUserId]. */
    fun markerNames(marker: String?, targetUserId: Int): Boolean =
        ProfileSetupRules.parseMarker(marker) == targetUserId
}
