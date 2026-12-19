package app.tekit.daemon.profile

/** A user in a profile group and the managed-profile flag reported by Android. */
internal data class ProfileUser(
    val userId: Int,
    val managed: Boolean,
) {
    companion object {
        /** `UserInfo.FLAG_MANAGED_PROFILE`. */
        private const val FLAG_MANAGED_PROFILE = 0x00000020

        fun fromFlags(userId: Int, flags: Int): ProfileUser = ProfileUser(
            userId = userId,
            managed = flags and FLAG_MANAGED_PROFILE != 0,
        )
    }
}
