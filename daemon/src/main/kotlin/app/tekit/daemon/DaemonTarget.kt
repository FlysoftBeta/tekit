package app.tekit.daemon

import android.content.Context
import app.tekit.daemon.profile.ProfileDevices
import app.tekit.daemon.profile.ProfileUser
import app.tekit.daemon.system.SettingsStore
import app.tekit.protocol.Endpoints

/** Validates the Managed Profile that hosts Primary. */
internal object DaemonTarget {
    fun isValid(userId: Int): Boolean = userId in 1..Endpoints.MAX_USER_ID

    fun requireValid(userId: Int): Int {
        require(isValid(userId)) { "daemon target $userId is not a managed App user" }
        return userId
    }

    fun requireSelected(userId: Int, system: Context, mainSettings: SettingsStore) {
        requireSelected(userId, ProfileDevices(system).profiles(Endpoints.USER_ID)) {
            mainSettings.global(Endpoints.MANAGED_PROFILE_USER_KEY)
        }
    }

    fun requireSelected(userId: Int, profiles: List<ProfileUser>, readProfileSetting: () -> String?) {
        require(profiles.any { it.userId == userId && it.managed }) {
            "daemon target $userId is not a managed profile of user ${Endpoints.USER_ID}"
        }
        val configuredUserId = checkNotNull(Endpoints.parseManagedProfileUserId(readProfileSetting())) {
            "missing or invalid ${Endpoints.MANAGED_PROFILE_USER_KEY} setting"
        }
        require(userId == configuredUserId) {
            "daemon target $userId does not match the configured managed profile user $configuredUserId"
        }
    }
}
