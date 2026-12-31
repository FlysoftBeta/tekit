package app.tekit.daemon

import android.util.Log
import app.tekit.daemon.system.Packages
import app.tekit.protocol.Endpoints
import app.tekit.protocol.AppRole
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Handlers
import app.tekit.protocol.HydrateAppsParams
import app.tekit.protocol.HydrateAppsResult
import app.tekit.protocol.HydrationState
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException

/**
 * Applies the App's managed-package plan and completes hydration in one exclusive RPC. The
 * separate restore and completion methods also serve peers using the two-step handshake. All of
 * them require `APP_READY`; `hydrateMain` schedules the NOT_HYDRATED to APP_READY conversion.
 */
internal class HydrationHandlers(private val runtime: DaemonRuntime) {
    fun register(handlers: Handlers) = with(handlers) {
        on(Methods.SystemHydrateMain) { hydrateFromCompanion() }
        on(Methods.SystemHydrateApps) { params -> hydrateApps(params) }
        on(Methods.SystemHydrateComplete) { hydrateComplete() }
        on(Methods.SystemHydrateApply) { plan -> applyHydration(plan) }
    }

    /** Companion schedules hydration through its independent daemon session. */
    private fun hydrateFromCompanion() {
        val session = runtime.companionSession
        if (session == null || session.role != AppRole.COMPANION) {
            throw RpcException(ErrorCode.PERMISSION_DENIED, "hydrateMain requires the Companion role")
        }
        when (runtime.hydration.state) {
            HydrationState.NOT_HYDRATED -> {
                if (runtime.hydration.requestHydrateFromExclusive() != HydrateAck.SCHEDULED) {
                    throw RpcException(ErrorCode.UNAVAILABLE, "the daemon did not accept hydrate")
                }
            }
            HydrationState.APP_READY -> runtime.hydration.requestHydrateFromExclusive()
            HydrationState.HYDRATED -> throw RpcException(
                ErrorCode.UNAVAILABLE,
                "hydrateMain requires NOT_HYDRATED or APP_READY; the daemon is HYDRATED",
            )
        }
    }

    private fun applyHydration(plan: HydrateAppsParams): HydrateAppsResult {
        val session = requireAttached()
        requireAppReady(Methods.SystemHydrateApply.name)
        requirePolicy()
        val targets = managedPackages(plan)
        return managedRestore(session).apply(targets) {
            requireCurrentSession(session)
            hydrateComplete()
        }
    }

    private fun hydrateApps(params: HydrateAppsParams): HydrateAppsResult {
        val session = requireAttached()
        requireAppReady(Methods.SystemHydrateApps.name)
        return managedRestore(session).restore(managedPackages(params))
    }

    private fun managedRestore(session: AppSession): HydrationPackageRestore {
        val packages = Packages(session.packageManager)
        return HydrationPackageRestore(
            hasRow = { runtime.mdmCatalog.queryByPackage(it) != null },
            restoreVisibility = { packageName ->
                requireCurrentSession(session)
                if (packages.isApplicationHidden(packageName)) {
                    packages.setApplicationHidden(packageName, false)
                }
            },
        )
    }

    private fun managedPackages(params: HydrateAppsParams): List<String> {
        val targets = lifecyclePackages(params.apps)
        if (Endpoints.APP_PACKAGE in targets) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "app.tekit is hydrated by the daemon and is not part of hydrateApps",
            )
        }
        return targets
    }

    private fun hydrateComplete() {
        requireAttached()
        requireAppReady(Methods.SystemHydrateComplete.name)
        requirePolicy()
        if (!runtime.hydration.complete()) {
            throw RpcException(
                ErrorCode.UNAVAILABLE,
                "the daemon cannot complete hydration from ${runtime.hydration.state}",
            )
        }
        runtime.resumeEnsureAfterHydration()
        Log.i(TAG, "hydration completed with the App's policy")
    }

    private fun requireAttached(): AppSession =
        runtime.session ?: throw RpcException(ErrorCode.UNAVAILABLE, "the App is not attached")

    private fun requireCurrentSession(session: AppSession) {
        if (runtime.session !== session) {
            throw RpcException(ErrorCode.DISCONNECTED, "the attached App session changed")
        }
    }

    private fun requirePolicy() {
        if (runtime.ensureEngine?.currentPolicy() == null) {
            throw RpcException(
                ErrorCode.UNAVAILABLE,
                "the App must push its policy before completing hydration",
            )
        }
    }

    private fun requireAppReady(method: String) {
        val state = runtime.hydration.state
        if (state != HydrationState.APP_READY) {
            throw RpcException(
                ErrorCode.UNAVAILABLE,
                "$method requires APP_READY; the daemon is $state",
            )
        }
    }

    private companion object {
        const val TAG = "tekit-daemon-hydration"
    }
}

/** Checks the proposed package set, then restores each item with its row still present. */
internal class HydrationPackageRestore(
    private val hasRow: (String) -> Boolean,
    private val restoreVisibility: (String) -> Unit,
) {
    fun apply(targets: List<String>, complete: () -> Unit): HydrateAppsResult {
        val report = LifecycleReport()
        for (packageName in targets) {
            try {
                requireRow(packageName)
            } catch (failure: Exception) {
                report.record("hydrate_catalogue", "check the row for $packageName", failure)
            }
        }
        if (!report.succeeded) return HydrateAppsResult(report.failures)
        val result = restore(targets)
        if (result.failures.isEmpty()) complete()
        return result
    }

    fun restore(targets: List<String>): HydrateAppsResult {
        val report = LifecycleReport()
        for (packageName in targets) {
            try {
                requireRow(packageName)
                restoreVisibility(packageName)
            } catch (failure: Exception) {
                report.record("hydrate_apps", "unhide $packageName", failure)
            }
        }
        return HydrateAppsResult(report.failures)
    }

    private fun requireRow(packageName: String) {
        if (!hasRow(packageName)) {
            throw RpcException(ErrorCode.NOT_FOUND, "the catalogue has no row for $packageName")
        }
    }
}
