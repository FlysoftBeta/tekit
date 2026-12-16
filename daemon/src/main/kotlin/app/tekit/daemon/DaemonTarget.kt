package app.tekit.daemon

import app.tekit.protocol.Endpoints

/**
 * The Android user a daemon instance serves: the managed profile of the managed Primary App.
 *
 * The main user is a fixed secondary scope of every daemon, never a daemon target. The command
 * parser accepts only a secondary user id here; [DaemonRuntime.start] additionally verifies with
 * the UserManager profile list that the target is a managed profile of the main user before the
 * daemon serves any request.
 */
internal object DaemonTarget {
    fun isValid(userId: Int): Boolean = userId in 1..Endpoints.MAX_USER_ID

    fun requireValid(userId: Int): Int {
        require(isValid(userId)) { "daemon target $userId is not a managed App user" }
        return userId
    }
}
