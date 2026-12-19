package app.tekit.daemon.companion

import app.tekit.daemon.mdm.HelperPolicyStore
import app.tekit.protocol.CompanionRemoveFailure
import app.tekit.protocol.CompanionRemoveResult
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcError
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe

/** The main-user packages and policy rows one `companion.remove` run may clean. */
internal object CompanionRemoveTargets {
    /** The only MDM catalogue row and install-whitelist entry of the main side. */
    val selfPackages: List<String> = listOf(Endpoints.APP_PACKAGE)

    /** The helper-policy rows tekit owns; no other row is removed. */
    val helperPolicyDevices: List<String> = listOf(
        HelperPolicyStore.USB_ADB_DEVICE,
        HelperPolicyStore.BLUETOOTH_DEVICE,
    )

    /**
     * The persistent-app entries tekit owns on the main side: tekit, the activation page and the
     * packages the main user's policy asked to keep resident.
     */
    fun persistentApps(alwaysRunApps: Collection<String>): List<String> =
        (listOf(Endpoints.APP_PACKAGE, Endpoints.ENGINEER_MODE_PACKAGE) + alwaysRunApps)
            .map(String::trim)
            .filter(String::isNotEmpty)
            .distinct()
}

internal const val COMPANION_REMOVE_CONFIRM_INTERVAL_MS = 200L
internal const val COMPANION_REMOVE_CONFIRM_CHECKS = 10

/** Only an absent package read confirms removal, including when the uninstall observer times out. */
internal fun uninstallMainCompanion(
    uninstall: () -> Unit,
    isInstalled: () -> Boolean,
    waitForRemoval: () -> Unit,
) {
    val uninstallFailure = try {
        uninstall()
        null
    } catch (failure: Exception) {
        failure
    }
    var readFailure: Exception? = null
    for (check in 0..COMPANION_REMOVE_CONFIRM_CHECKS) {
        try {
            if (!isInstalled()) return
            readFailure = null
        } catch (failure: Exception) {
            readFailure = failure
        }
        if (check < COMPANION_REMOVE_CONFIRM_CHECKS) waitForRemoval()
    }
    if (readFailure == null && uninstallFailure != null) throw uninstallFailure
    val detail = when {
        readFailure != null -> "package state could not be read: ${readFailure.describe()}"
        else -> "the package is still installed after the confirmation window"
    }
    throw RpcException(ErrorCode.TIMEOUT, "main Companion removal could not be confirmed: $detail")
}

/** The failures of one `companion.remove` run, in execution order. */
internal class CompanionRemoveReport {
    private val entries = mutableListOf<CompanionRemoveFailure>()

    val failures: List<CompanionRemoveFailure>
        get() = entries.toList()

    val succeeded: Boolean
        get() = entries.isEmpty()

    fun result(): CompanionRemoveResult = CompanionRemoveResult(failures)

    fun record(error: RpcError) {
        entries += CompanionRemoveFailure(error)
    }

    fun record(what: String, failure: Exception) {
        entries += CompanionRemoveFailure(companionRemoveError(what, failure))
    }
}

/**
 * Converts one failed main-side operation into the wire error. An [RpcException] keeps its code and
 * message, prefixed with the operation; anything else becomes [ErrorCode.INTERNAL].
 */
internal fun companionRemoveError(what: String, failure: Exception): RpcError {
    if (failure is RpcException) {
        val detail = failure.message?.takeIf { it.isNotBlank() } ?: failure.code.name
        return RpcError(failure.code, "$what: $detail")
    }
    return RpcError(ErrorCode.INTERNAL, "could not $what: ${failure.describe()}")
}
