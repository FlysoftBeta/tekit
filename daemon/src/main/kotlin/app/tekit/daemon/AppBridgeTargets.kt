package app.tekit.daemon

import app.tekit.protocol.Endpoints

/** The provider user and the expected reply user of one App bridge. */
internal data class BridgeTarget(
    val providerUserId: Int,
    val expectedUserId: Int,
)

/** The App bridges a daemon instance owns: the managed Primary and the main Companion. */
internal data class DaemonBridgeTargets(
    val primary: BridgeTarget,
    val companion: BridgeTarget,
)

/**
 * The bridge targets for a daemon targeting the managed [targetUserId].
 *
 * The primary bridge opens the target user's provider and expects that user's App. The companion
 * bridge opens the main-user provider and expects the main-user App. The main user is never a
 * daemon target.
 */
internal fun daemonBridgeTargets(targetUserId: Int): DaemonBridgeTargets {
    DaemonTarget.requireValid(targetUserId)
    return DaemonBridgeTargets(
        primary = BridgeTarget(targetUserId, targetUserId),
        companion = BridgeTarget(Endpoints.USER_ID, Endpoints.USER_ID),
    )
}
