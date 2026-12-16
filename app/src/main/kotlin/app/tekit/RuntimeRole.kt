package app.tekit

/**
 * Phase 3B runtime role of this App process.
 *
 * The role is resolved from the process's Android user and the profile migration journal; it is
 * never persisted as product state. [CONSOLE] is the original main-user console. [PRIMARY] is the
 * main App inside the managed profile. [COMPANION] is the optional main-user process. [UNSUPPORTED]
 * is a non-main user that has only its own profile and cannot be a Primary.
 *
 * This gate only keeps non-Console roles off Console-only startup, activation and handshake side
 * effects. Companion's own minimal page and companion session are separate from it.
 */
enum class RuntimeRole {
    CONSOLE,
    PRIMARY,
    COMPANION,
    UNSUPPORTED,
}

/**
 * Pure role table used at App startup.
 *
 * The journal is only a migration recovery hint. A user-0 process without a journal is a Companion
 * when a managed profile is already present, otherwise it stays the existing Console. For that
 * no-journal case, a failed profile query (`null`) keeps the existing Console behavior.
 */
object RoleResolver {
    /**
     * Resolves the current runtime role.
     *
     * - Non-main users are Primary, except a user that sees only its own profile.
     * - A main-user process with a handed-off or activation-requested journal is a Companion.
     * - A prepared main-user process is still the Console that owns the migration.
     * - A main user with no journal is a Companion only when another profile exists.
     */
    fun resolve(
        currentUserId: Int,
        phase: ProfileJournalPhase,
        profileCount: Int?,
    ): RuntimeRole {
        if (currentUserId != 0) {
            return if (profileCount == 1) RuntimeRole.UNSUPPORTED else RuntimeRole.PRIMARY
        }
        return when (phase) {
            ProfileJournalPhase.ACTIVATION_REQUESTED,
            ProfileJournalPhase.HANDED_OFF,
            -> RuntimeRole.COMPANION
            ProfileJournalPhase.PREPARED -> RuntimeRole.CONSOLE
            ProfileJournalPhase.NONE ->
                if (profileCount != null && profileCount > 1) {
                    RuntimeRole.COMPANION
                } else {
                    RuntimeRole.CONSOLE
                }
        }
    }
}
