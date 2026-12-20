package app.tekit.daemon

import app.tekit.protocol.Endpoints

/**
 * The Android user a daemon instance serves: the managed profile of the managed Primary App.
 *
 * [DaemonRuntime.start] verifies the target against the bootstrap profile setting and the main
 * user's managed profile list before acquiring the instance lock.
 */
internal object DaemonTarget {
    fun isValid(userId: Int): Boolean = userId in 1..Endpoints.MAX_USER_ID

    fun requireValid(userId: Int): Int {
        require(isValid(userId)) { "daemon target $userId is not a managed App user" }
        return userId
    }

    fun requireConfiguredProfile(userId: Int, profileSetting: String?) {
        val configuredUserId = checkNotNull(Endpoints.parseManagedProfileUserId(profileSetting)) {
            "missing or invalid ${Endpoints.MANAGED_PROFILE_USER_KEY} setting"
        }
        require(userId == configuredUserId) {
            "daemon target $userId does not match the configured managed profile user $configuredUserId"
        }
    }
}
