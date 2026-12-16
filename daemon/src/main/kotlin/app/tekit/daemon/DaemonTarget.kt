package app.tekit.daemon

import app.tekit.protocol.Endpoints

/**
 * The Android user a daemon instance serves: the managed profile of the managed Primary App.
 *
 * The main user is a fixed secondary scope of every daemon, never a daemon target. A user id is a
 * valid target only when it names a managed-profile user rather than the main user.
 */
internal object DaemonTarget {
    fun isValid(userId: Int): Boolean = userId in 1..Endpoints.MAX_USER_ID

    fun requireValid(userId: Int): Int {
        require(isValid(userId)) { "daemon target $userId is not a managed App user" }
        return userId
    }
}
