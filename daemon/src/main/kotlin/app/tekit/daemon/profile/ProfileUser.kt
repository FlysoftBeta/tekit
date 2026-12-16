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
