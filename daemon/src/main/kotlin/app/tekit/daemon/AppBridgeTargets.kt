package app.tekit.daemon

import app.tekit.protocol.Endpoints

/** The Android user for each of the daemon's App bridges. */
internal data class DaemonBridgeTargets(
    val primaryUserId: Int,
    val companionUserId: Int,
)

/** Routes Primary to the target Managed Profile and Companion to Main User. */
internal fun daemonBridgeTargets(targetUserId: Int): DaemonBridgeTargets =
    DaemonBridgeTargets(
        primaryUserId = DaemonTarget.requireValid(targetUserId),
        companionUserId = Endpoints.USER_ID,
    )
