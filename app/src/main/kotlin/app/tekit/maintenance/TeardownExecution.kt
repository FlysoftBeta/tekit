package app.tekit.maintenance

import app.tekit.DaemonClient
import app.tekit.bridge.IDaemonService
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.TeardownParams
import app.tekit.protocol.TeardownResult
import app.tekit.protocol.TeardownStep
import app.tekit.state.AppState

/** Builds the teardown plan from the managed package set and full catalogue scope. */
internal object TeardownRequest {
    fun actionKeyParams(state: AppState): TeardownParams? =
        if (state.config.allowActionKeyUninstall) params(state).copy(fromActionKey = true) else null

    fun params(state: AppState): TeardownParams =
        TeardownParams(
            steps = TeardownStep.entries,
            managedApps = state.managedApps,
            mdmPackages = (state.mdmScope + state.managedApps).distinct(),
        )
}

internal data class TeardownExecution(
    val result: TeardownResult,
    val selfRemovalPending: Boolean = false,
)

internal suspend fun executeTeardown(
    client: DaemonClient,
    daemon: IDaemonService,
    plan: TeardownParams,
): TeardownExecution {
    val timeout = plan.replyTimeoutMs()
    return try {
        TeardownExecution(client.call(Methods.TeardownExecute, plan, timeout, expectedDaemon = daemon))
    } catch (failure: RpcException) {
        if (failure.code != ErrorCode.UNKNOWN_METHOD) throw failure
        val result = client.call(Methods.Teardown, plan, timeout, expectedDaemon = daemon)
        TeardownExecution(
            result = result,
            selfRemovalPending = result.failures.isEmpty() && TeardownStep.UNINSTALL_SELF in plan.steps,
        )
    }
}

internal fun TeardownParams.replyTimeoutMs(): Long {
    val packages = if (TeardownStep.UNINSTALL_APPS in steps) managedApps.distinct().size else 0
    val self = if (TeardownStep.UNINSTALL_SELF in steps) 1 else 0
    return TEARDOWN_RPC_MARGIN_MS + (packages.toLong() + self) * Methods.PACKAGE_UNINSTALL_WAIT_MS
}

private const val TEARDOWN_RPC_MARGIN_MS = 30_000L
