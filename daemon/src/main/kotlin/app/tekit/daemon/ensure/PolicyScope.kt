package app.tekit.daemon.ensure

import app.tekit.daemon.mdm.HelperPolicyStore
import app.tekit.daemon.system.AppOps
import app.tekit.daemon.system.Packages
import app.tekit.daemon.system.SettingsStore
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException

/**
 * The user-scoped services one [EnsureEngine] reconciles.
 *
 * [settings] carries the secure settings of the scope's user, [packages] is the package service
 * for the same user and [appUid] is the UID of tekit's App in that user. [appOps] and
 * [helperPolicy] are device-wide and shared by every scope.
 */
internal class PolicyScope(
    val settings: SettingsStore,
    val packages: () -> Packages?,
    val appUid: () -> Int?,
    val appOps: AppOps,
    val helperPolicy: HelperPolicyStore,
)

/**
 * The App UID for the main user's scope: the companion App's session UID once it is attached,
 * otherwise the package lookup's result. A package that is not installed resolves to null.
 */
internal fun mainScopeAppUid(companionAppUid: Int?, lookup: () -> Int?): Int? =
    companionAppUid ?: try {
        lookup()
    } catch (failure: RpcException) {
        if (failure.code == ErrorCode.NOT_FOUND) null else throw failure
    }

/**
 * Whether tekit's App is installed in the main user, derived from the package service lookup. A
 * missing package and an unreadable package state both leave the main ensure gate closed, so the
 * ensure never writes or starts on an installation state it cannot confirm.
 */
internal fun mainPackageInstalled(lookup: () -> Int?): Boolean = try {
    lookup() != null
} catch (_: RpcException) {
    false
}
