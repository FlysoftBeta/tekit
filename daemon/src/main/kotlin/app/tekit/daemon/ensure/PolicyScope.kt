package app.tekit.daemon.ensure

import app.tekit.daemon.mdm.HelperPolicyStore
import app.tekit.daemon.system.Packages
import app.tekit.daemon.system.SettingsStore
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException

/**
 * The user-scoped services one [EnsureEngine] reconciles.
 *
 * [settings] carries the secure settings of the scope's user, [packages] is the package service
 * for the same user and [companionPresent] checks for Companion before the snapshot reads
 * accessibility settings. [helperPolicy] is device-wide.
 */
internal class PolicyScope(
    val settings: SettingsStore,
    val packages: () -> Packages?,
    val companionPresent: () -> Boolean,
    val helperPolicy: HelperPolicyStore,
)

/**
 * For permission readback, an attached Companion session or a successful package lookup
 * establishes presence.
 */
internal fun mainCompanionPresent(companionAttached: Boolean, lookup: () -> Int?): Boolean =
    companionAttached || try {
        lookup() != null
    } catch (failure: RpcException) {
        if (failure.code == ErrorCode.NOT_FOUND) false else throw failure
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
