package app.tekit.daemon

import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException

/**
 * The Phase 3B main scope rule for the methods that operate on the main user's state.
 *
 * A daemon instance targets one user. The methods in [names] read or write the main user's VPN
 * restore and teardown state, display baseline and self-update, so the instance serves them only
 * while its target is the main user. Methods outside [names] keep their own target semantics;
 * `system.policy`, `system.permissions` and `system.repair` select the ensure engine for their
 * policy scope.
 *
 * The main Companion session is read-only and does not carry a main scope for these operations.
 * The rule belongs to the request's scope, not to the method names permanently; a future explicit
 * main-scoped request can serve them from a daemon targeting another user.
 */
internal object MainScopedMethods {
    private val names: Set<String> = setOf(
        Methods.VpnRestore.name,
        Methods.DisplayBaseline.name,
        Methods.DisplayTry.name,
        Methods.DisplayConfirm.name,
        Methods.DisplayCancel.name,
        Methods.Teardown.name,
        Methods.UpdateInstall.name,
    )

    /** True when [method] is part of the Phase 3B main scope rule. */
    fun requiresMainTarget(method: String): Boolean = method in names

    /** True when a daemon targeting [targetUserId] may run [method] under this rule. */
    fun allows(method: String, targetUserId: Int): Boolean =
        targetUserId == Endpoints.USER_ID || !requiresMainTarget(method)

    /**
     * The refusal for [operation] when the daemon targets [targetUserId], or null when the target
     * is the main user. [detail] names why the non-main target has no alternative for the
     * operation.
     */
    fun refusal(operation: String, targetUserId: Int, detail: String? = null): RpcException? {
        if (targetUserId == Endpoints.USER_ID) return null
        val reason = detail ?: "this operation is served only by a daemon targeting the main user"
        return RpcException(
            ErrorCode.PERMISSION_DENIED,
            "$operation requires the main user target (target is $targetUserId): $reason; " +
                "no request-scoped main scope is available for this operation",
        )
    }
}
