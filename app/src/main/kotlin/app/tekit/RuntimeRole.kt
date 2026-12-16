package app.tekit

/**
 * Runtime role of this App process, resolved from the process's Android user and the public profile
 * list; it is never persisted as product state. [PRIMARY] is the main App inside the managed
 * profile. [COMPANION] is the main-user process. [UNSUPPORTED] is a non-main user that sees only its
 * own profile and cannot be a Primary.
 */
enum class RuntimeRole {
    PRIMARY,
    COMPANION,
    UNSUPPORTED,
}

/** Pure role table used at App startup. */
object RoleResolver {
    /**
     * Resolves the current runtime role.
     *
     * - A main-user process is a Companion.
     * - A non-main user that sees only its own profile is Unsupported.
     * - Every other non-main user is Primary; a failed profile query (`null`) resolves to Primary.
     */
    fun resolve(currentUserId: Int, profileCount: Int?): RuntimeRole {
        if (currentUserId == 0) {
            return RuntimeRole.COMPANION
        }
        return if (profileCount == 1) RuntimeRole.UNSUPPORTED else RuntimeRole.PRIMARY
    }
}
