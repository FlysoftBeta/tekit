package app.tekit.daemon

import android.util.Log
import app.tekit.daemon.mdm.HydrationCatalogueFile
import app.tekit.daemon.system.Packages
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Handlers
import app.tekit.protocol.HydrateAppsParams
import app.tekit.protocol.HydrateAppsResult
import app.tekit.protocol.HydrationState
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe

/**
 * The two hydration methods the attached App drives: unhide the managed packages with the App's
 * current package service, then finish hydration once the App has pushed its normal policy.
 */
internal class HydrationHandlers(private val runtime: DaemonRuntime) {
    fun register(handlers: Handlers) = with(handlers) {
        on(Methods.SystemHydrateApps) { params -> hydrateApps(params) }
        on(Methods.SystemHydrateComplete) { hydrateComplete() }
    }

    private fun hydrateApps(params: HydrateAppsParams): HydrateAppsResult {
        val session = runtime.session
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "the App is not attached")
        requireHydrating(Methods.SystemHydrateApps.name)
        val packages = Packages(session.packageManager)
        val targets = lifecyclePackages(params.apps)
        if (Endpoints.APP_PACKAGE in targets) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "app.tekit is hydrated by the daemon and is not part of hydrateApps",
            )
        }
        val report = LifecycleReport()
        for (packageName in targets) {
            try {
                // The retained snapshot is only a recovery hint; the provider row is what mdmservice
                // matches. A package must not become visible before its own row is restored.
                if (runtime.mdmCatalog.queryByPackage(packageName) == null) {
                    report.record(
                        "hydrate_apps",
                        "unhide $packageName",
                        RpcException(
                            ErrorCode.NOT_FOUND,
                            "the catalogue has no row for $packageName",
                        ),
                    )
                    continue
                }
                if (!packages.isApplicationHidden(packageName)) {
                    continue
                }
                packages.setApplicationHidden(packageName, false)
            } catch (failure: Exception) {
                report.record("hydrate_apps", "unhide $packageName", failure)
            }
        }
        return HydrateAppsResult(report.failures)
    }

    private fun hydrateComplete() {
        runtime.session ?: throw RpcException(ErrorCode.UNAVAILABLE, "the App is not attached")
        requireHydrating(Methods.SystemHydrateComplete.name)
        val engine = runtime.ensureEngine
        if (engine == null || engine.currentPolicy() == null) {
            throw RpcException(
                ErrorCode.UNAVAILABLE,
                "the App must push its policy before completing hydration",
            )
        }
        if (!runtime.hydration.complete()) {
            throw RpcException(
                ErrorCode.UNAVAILABLE,
                "the daemon cannot complete hydration from ${runtime.hydration.state}",
            )
        }
        runtime.mdmCatalog.clearRetainedCatalogue()
        clearHydrationCatalogue()
        runtime.resumeEnsureAfterHydration()
        Log.i(TAG, "hydration completed with the App's policy")
    }

    /**
     * Removes the dehydrate-to-hydrate snapshot after the App restored the rows. A failed delete is
     * recorded but never turns the completed hydration into a failure.
     */
    private fun clearHydrationCatalogue() {
        try {
            if (!HydrationCatalogueFile.delete()) {
                val message =
                    "could not delete ${HydrationCatalogueFile.PATH} after hydration completed"
                runtime.recordError(message)
                Log.w(TAG, message)
            }
        } catch (failure: Exception) {
            val message =
                "could not delete ${HydrationCatalogueFile.PATH}: ${failure.describe()}"
            runtime.recordError(message)
            Log.w(TAG, message, failure)
        }
    }

    private fun requireHydrating(method: String) {
        val state = runtime.hydration.state
        if (state != HydrationState.HYDRATING) {
            throw RpcException(
                ErrorCode.UNAVAILABLE,
                "$method requires HYDRATING; the daemon is $state",
            )
        }
    }

    private companion object {
        const val TAG = "tekit-daemon-hydration"
    }
}
