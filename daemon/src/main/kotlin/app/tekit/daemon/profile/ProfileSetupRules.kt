package app.tekit.daemon.profile

import app.tekit.protocol.Endpoints

/** What the uid 1000 setup helper does with the profile group of the main user. */
internal enum class ProfileSetupAction {
    CREATE,
    ADOPT,
    CONFLICT,
}

/**
 * The helper's decision. [userId] is the marker's user id for [ProfileSetupAction.ADOPT] and null
 * otherwise; [conflict] names the rule when the action is [ProfileSetupAction.CONFLICT].
 */
internal data class ProfileSetupDecision(
    val action: ProfileSetupAction,
    val userId: Int? = null,
    val conflict: String? = null,
)

/**
 * The marker and profile rules of the uid 1000 setup helper, independent of Android types.
 *
 * The helper writes the Settings.Global marker right after creating a profile. A device with a
 * managed profile and no marker is not adopted: the missing marker cannot prove the profile
 * belongs to tekit. A valid marker is adopted only when it names the sole managed profile of the
 * main user and that profile is enabled and not quiet. The helper never enables or un-quiets a
 * profile and never replaces an existing marker.
 */
internal object ProfileSetupRules {
    /** The profile name the helper creates. */
    const val PROFILE_NAME = "tekit"

    const val CONFLICT_EXISTING_WITHOUT_MARKER = "existing_without_marker"
    const val CONFLICT_MARKER_INVALID = "marker_invalid"
    const val CONFLICT_PROFILE_MISSING = "profile_missing"
    const val CONFLICT_PROFILE_MISMATCH = "profile_mismatch"
    const val CONFLICT_MULTIPLE = "multiple"
    const val CONFLICT_DISABLED = "disabled"
    const val CONFLICT_QUIET = "quiet"

    /** A profile user id other than the main user and within the user id range. */
    fun isValidUserId(userId: Int): Boolean = userId in 1..Endpoints.MAX_USER_ID

    fun parseMarker(raw: String?): Int? = raw?.toIntOrNull()?.takeIf(::isValidUserId)

    fun decide(
        parentUserId: Int,
        users: List<ProfileUser>,
        marker: String?,
    ): ProfileSetupDecision {
        val managed = users.filter { it.managed && it.userId != parentUserId }
        if (marker == null) {
            return if (managed.isEmpty()) {
                ProfileSetupDecision(ProfileSetupAction.CREATE)
            } else {
                ProfileSetupDecision(
                    ProfileSetupAction.CONFLICT,
                    conflict = CONFLICT_EXISTING_WITHOUT_MARKER,
                )
            }
        }
        val markerId = parseMarker(marker)
            ?: return ProfileSetupDecision(
                ProfileSetupAction.CONFLICT,
                conflict = CONFLICT_MARKER_INVALID,
            )
        if (managed.isEmpty()) {
            return ProfileSetupDecision(
                ProfileSetupAction.CONFLICT,
                conflict = CONFLICT_PROFILE_MISSING,
            )
        }
        if (managed.size > 1) {
            return ProfileSetupDecision(
                ProfileSetupAction.CONFLICT,
                conflict = CONFLICT_MULTIPLE,
            )
        }
        val profile = managed.single()
        if (profile.userId != markerId) {
            return ProfileSetupDecision(
                ProfileSetupAction.CONFLICT,
                conflict = CONFLICT_PROFILE_MISMATCH,
            )
        }
        val conflict = when {
            !profile.enabled -> CONFLICT_DISABLED
            profile.quietMode -> CONFLICT_QUIET
            else -> null
        }
        return if (conflict == null) {
            ProfileSetupDecision(ProfileSetupAction.ADOPT, userId = markerId)
        } else {
            ProfileSetupDecision(ProfileSetupAction.CONFLICT, conflict = conflict)
        }
    }
}

/** One installed package and its `ApplicationInfo.flags` read from the main user by the helper. */
internal data class ProfilePackageFact(val name: String, val flags: Int)

/**
 * Applies the App's packaged package policy to the main user's installed package facts.
 * [SystemPackageFilter] keeps the system packages (including updated system apps), removes the
 * retained 14 packages and sorts the result into the `disallowedPackages` argument of profile
 * creation.
 */
internal object ProfileSetupPackages {
    fun systemPackages(facts: List<ProfilePackageFact>): List<SystemPackage> = facts.map { fact ->
        SystemPackage(
            name = fact.name,
            isSystem = SystemPackageFilter.isSystemPackage(fact.flags),
        )
    }

    fun disallowedPackages(facts: List<ProfilePackageFact>): List<String> =
        SystemPackageFilter.disallowedPackages(systemPackages(facts))
}

/**
 * The helper arguments. The adb bootstrap invokes `ProfileSetupMain --result <path>`; the flag
 * appears once and its value must be non-blank.
 */
internal data class ProfileSetupArgs(
    val resultPath: String,
) {
    companion object {
        fun parse(args: Array<String>): ProfileSetupArgs? {
            if (args.size != 2 || args[0] != RESULT_FLAG || args[1].isBlank()) {
                return null
            }
            return ProfileSetupArgs(args[1])
        }

        /** Best-effort result path for a malformed invocation, so a failure can still be reported. */
        fun resultPathOf(args: Array<String>): String? {
            val index = args.indexOf(RESULT_FLAG)
            return if (index >= 0) {
                args.getOrNull(index + 1)?.takeIf { it.isNotBlank() }
            } else {
                null
            }
        }

        private const val RESULT_FLAG = "--result"
    }
}

/** The two contents of the helper's result file: one line with the user id or the failure reason. */
internal object ProfileSetupResult {
    fun success(userId: Int): String = "userId=$userId"

    fun failure(reason: String): String = "error=${singleLine(reason)}"

    fun singleLine(reason: String): String = reason
        .replace(WHITESPACE, " ")
        .trim()
        .ifEmpty { UNKNOWN_FAILURE }

    private val WHITESPACE = Regex("\\s+")
    private const val UNKNOWN_FAILURE = "profile setup failed"
}
