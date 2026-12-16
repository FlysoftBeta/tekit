package app.tekit.daemon

import app.tekit.protocol.Endpoints

/** The provider user and the expected reply user of one App bridge. */
internal data class BridgeTarget(
    val providerUserId: Int,
    val expectedUserId: Int,
)

/** The App bridges a daemon instance owns. */
internal data class DaemonBridgeTargets(
    val primary: BridgeTarget,
    val companion: BridgeTarget?,
)

/**
 * The bridge targets for a daemon targeting [targetUserId].
 *
 * The primary bridge opens the target user's provider and expects that user's App. A daemon
 * targeting another user also has a companion bridge, which opens the main-user provider and
 * expects the main-user App. A daemon targeting the main user has no companion bridge.
 */
internal fun daemonBridgeTargets(targetUserId: Int): DaemonBridgeTargets {
    val primary = BridgeTarget(targetUserId, targetUserId)
    val companion = if (targetUserId == Endpoints.USER_ID) {
        null
    } else {
        BridgeTarget(Endpoints.USER_ID, Endpoints.USER_ID)
    }
    return DaemonBridgeTargets(primary, companion)
}
