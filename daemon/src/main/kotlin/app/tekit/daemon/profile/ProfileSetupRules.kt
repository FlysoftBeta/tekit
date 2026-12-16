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

/**
 * Reads the system package list of the bootstrap helper. The file contains one package name per
 * line; blank lines and surrounding whitespace are ignored, and every listed package is treated as
 * a system package. [SystemPackageFilter] then removes the retained 14 packages and sorts the
 * result into the `disallowedPackages` argument of profile creation.
 */
internal object ProfileSetupPackages {
    fun systemPackages(text: String): List<SystemPackage> = text.lineSequence()
        .map(String::trim)
        .filter(String::isNotEmpty)
        .map { SystemPackage(it, isSystem = true) }
        .toList()

    fun disallowedPackages(text: String): List<String> =
        SystemPackageFilter.disallowedPackages(systemPackages(text))
}

/**
 * The helper arguments. The adb bootstrap invokes
 * `ProfileSetupMain --packages <file> --result <path>`; either flag order is accepted, each flag
 * once, and both values must be non-blank.
 */
internal data class ProfileSetupArgs(
    val packagesPath: String,
    val resultPath: String,
) {
    companion object {
        fun parse(args: Array<String>): ProfileSetupArgs? {
            if (args.size != 4) {
                return null
            }
            var packagesPath: String? = null
            var resultPath: String? = null
            var index = 0
            while (index < args.size) {
                val flag = args[index]
                val value = args[index + 1]
                if (value.isBlank()) {
                    return null
                }
                when (flag) {
                    "--packages" -> {
                        if (packagesPath != null) return null
                        packagesPath = value
                    }
                    "--result" -> {
                        if (resultPath != null) return null
                        resultPath = value
                    }
                    else -> return null
                }
                index += 2
            }
            return if (packagesPath != null && resultPath != null) {
                ProfileSetupArgs(packagesPath, resultPath)
            } else {
                null
            }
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
