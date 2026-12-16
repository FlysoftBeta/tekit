package app.tekit.daemon.system

import app.tekit.daemon.ensure.mainScopeAppUid
import app.tekit.protocol.Endpoints

/**
 * The user-scoped services and App UID one `vpn.restore` run uses.
 *
 * A daemon targeting the main user selects the target user's settings, package service and App
 * UID. A daemon targeting another user selects the main user's settings and package service and the
 * main App's UID; the target user's services are not used.
 */
internal data class VpnRestoreScope<S, P>(
    val settings: S,
    val packages: P?,
    val appUid: Int?,
)

/**
 * Selects the `vpn.restore` scope for [targetUserId].
 *
 * The main App UID comes from the companion session when it is attached, otherwise from the main
 * package service. With no companion session and no main package service there is no package
 * service and no App UID. A main App that is not installed resolves to no App UID; other lookup
 * failures propagate.
 */
internal fun <S, P> selectVpnRestoreScope(
    targetUserId: Int,
    targetSettings: S,
    targetPackages: P?,
    targetAppUid: Int?,
    mainSettings: S,
    mainPackages: P?,
    companionAppUid: Int?,
    mainAppUid: (P) -> Int?,
): VpnRestoreScope<S, P> =
    if (targetUserId == Endpoints.USER_ID) {
        VpnRestoreScope(
            settings = targetSettings,
            packages = targetPackages,
            appUid = targetAppUid,
        )
    } else {
        VpnRestoreScope(
            settings = mainSettings,
            packages = mainPackages,
            appUid = mainScopeAppUid(companionAppUid) { mainPackages?.let(mainAppUid) },
        )
    }
