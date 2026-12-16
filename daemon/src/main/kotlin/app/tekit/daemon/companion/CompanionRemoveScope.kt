package app.tekit.daemon.companion

import app.tekit.daemon.ensure.mainScopeAppUid
import app.tekit.daemon.ensure.selectEnsureEngine
import app.tekit.daemon.mdm.HelperPolicyStore
import app.tekit.protocol.CompanionRemoveFailure
import app.tekit.protocol.CompanionRemoveResult
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcError
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe

/**
 * The main-user services one `companion.remove` run uses.
 *
 * The settings, package service, installer, display and ensure engine always belong to the main
 * user, whatever user the daemon targets. A daemon targeting the main user selects the main
 * user's target engine; a daemon targeting another user selects its main-user engine.
 */
internal data class CompanionRemoveScope<S, P, I, D, E>(
    val settings: S,
    val packages: P?,
    val installer: I?,
    val display: D,
    val ensureEngine: E?,
    val appUid: Int?,
)

/**
 * Selects the main-user scope for `companion.remove`.
 *
 * The target-user services never enter the selection. The main App UID comes from the primary
 * session when the daemon targets the main user, from the attached companion session when the
 * daemon targets another user, and otherwise from the main package service. An absent main App
 * resolves to no UID; other lookup failures propagate.
 */
internal fun <S, P, I, D, E> selectCompanionRemoveScope(
    targetUserId: Int,
    targetAppUid: Int?,
    companionAppUid: Int?,
    mainSettings: S,
    mainPackages: P?,
    mainInstaller: I?,
    mainDisplay: D,
    targetEnsureEngine: E?,
    mainEnsureEngine: E?,
    mainAppUid: (P) -> Int?,
): CompanionRemoveScope<S, P, I, D, E> {
    val appUidHint = if (targetUserId == Endpoints.USER_ID) targetAppUid else companionAppUid
    return CompanionRemoveScope(
        settings = mainSettings,
        packages = mainPackages,
        installer = mainInstaller,
        display = mainDisplay,
        ensureEngine = selectEnsureEngine(targetUserId, targetEnsureEngine, mainEnsureEngine),
        appUid = mainScopeAppUid(appUidHint) { mainPackages?.let(mainAppUid) },
    )
}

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
