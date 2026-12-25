package app.tekit.daemon.dehydrate

import android.util.Log
import app.tekit.daemon.DaemonRuntime
import app.tekit.daemon.LifecycleReport
import app.tekit.daemon.ensure.EnsureTargets
import app.tekit.daemon.mdm.HydrationCatalogueFile
import app.tekit.daemon.mdm.MdmPolicyCleanup
import app.tekit.daemon.lifecyclePackages
import app.tekit.daemon.system.Packages
import app.tekit.daemon.system.SystemAssociationRestore
import app.tekit.protocol.DehydrateParams
import app.tekit.protocol.DehydrateResult
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Handlers
import app.tekit.protocol.MdmRow
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe

/**
 * `system.dehydrate`: a reversible suspension that releases tekit's system associations, hides the
 * App's packages and tekit, and deletes the MDM catalogue without touching permission or AppOps
 * grants. The daemon stays alive in `DEHYDRATED`; it never shuts down, uninstalls itself or restarts
 * Ensure.
 */
internal class DehydrateHandlers(private val runtime: DaemonRuntime) {
    fun register(handlers: Handlers) = with(handlers) {
        on(Methods.SystemDehydrate) { params -> dehydrate(params) }
    }

    private fun dehydrate(params: DehydrateParams): DehydrateResult {
        runtime.session ?: throw RpcException(ErrorCode.UNAVAILABLE, "the App is not attached")
        val packages = runtime.packages
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "the package service is not available")
        val targets = lifecyclePackages(params.apps)
        if (Endpoints.APP_PACKAGE in targets) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "app.tekit is hidden separately and is not part of the apps list",
            )
        }
        if (!runtime.hydration.beginDehydrate()) {
            throw RpcException(
                ErrorCode.UNAVAILABLE,
                "the daemon cannot dehydrate from ${runtime.hydration.state}",
            )
        }
        val report = LifecycleReport()
        try {
            cleanup(packages, targets, report)
        } finally {
            runtime.hydration.finishDehydrate()
        }
        Log.i(TAG, "dehydrate finished in ${runtime.hydration.state} with ${report.failures.size} failures")
        return DehydrateResult(report.failures)
    }

    private fun cleanup(packages: Packages, targets: List<String>, report: LifecycleReport) {
        val engine = runtime.ensureEngine
        val oldPolicy = try {
            engine?.pause()
        } catch (failure: Exception) {
            report.record("ensure", "stop the ensure engine", failure)
            null
        }
        try {
            engine?.clearPolicy()
        } catch (failure: Exception) {
            report.record("ensure", "reset the ensure policy", failure)
        }

        val associations = SystemAssociationRestore(runtime.settings, packages)
        attempt(report, "accessibility", "remove tekit's accessibility service") {
            associations.removeAccessibility()
        }
        attempt(report, "always_on_vpn", "clear tekit's always-on VPN") {
            associations.clearAlwaysOnVpn()
        }
        attempt(report, "vpn_confirm", "restore the VPN confirmation dialog") {
            associations.restoreVpnConfirmDialog()
        }
        attempt(report, "vpn_icon", "remove the VPN icon from the blacklist") {
            associations.removeVpnIcon()
        }
        attempt(report, "assistant", "clear tekit's assistant") {
            associations.clearAssistant()
        }
        attempt(report, "documents_ui", "restore ${EnsureTargets.DOCUMENTS_UI_PACKAGE}") {
            associations.restoreDocumentsUi()
        }
        val persistent = lifecyclePackages(
            listOf(Endpoints.APP_PACKAGE, Endpoints.ENGINEER_MODE_PACKAGE) +
                targets +
                oldPolicy?.alwaysRunApps.orEmpty(),
        )
        attempt(report, "persistent_apps", "remove tekit's persistent-app entries") {
            associations.removePersistentApps(persistent)
        }
        attempt(report, "display", "revert the display density trial") {
            runtime.display.cancel()
        }

        val policyCleanup = MdmPolicyCleanup(runtime.settings, runtime.helperPolicy)
        val mdmInstalled = try {
            MdmPolicyCleanup.mdmServiceInstalled(packages)
        } catch (failure: Exception) {
            report.record("mdm_policy", "look up ${Endpoints.MDM_SERVICE_PACKAGE}", failure)
            false
        }

        // Hide every app before any MDM policy/whitelist cleanup so no visible app is exposed to
        // mdmservice with its policy already removed. Only a package this run knows is hidden may
        // lose its catalogue row: mdmservice uninstalls a visible package that has no row.
        val hidden = LinkedHashSet<String>()
        for (packageName in targets) {
            if (hidePackage(packages, packageName, report)) {
                hidden += packageName
            }
        }
        if (hidePackage(packages, Endpoints.APP_PACKAGE, report)) {
            hidden += Endpoints.APP_PACKAGE
        }

        if (mdmInstalled) {
            policyCleanup.removeHelperPolicies { device, failure ->
                report.record("mdm_policy", "remove tekit's MDM policy $device", failure)
            }
        }
        val whitelist = lifecyclePackages(listOf(Endpoints.APP_PACKAGE) + targets)
        attempt(report, "install_whitelist", "remove the apps from the install whitelist") {
            policyCleanup.removeInstallWhitelist(whitelist)
        }
        if (mdmInstalled) {
            attempt(report, "mdm_refresh", "refresh the MDM catalogue") {
                runtime.mdmCatalog.sendRefreshBroadcast(runtime.system)
            }
            deleteCatalogue(hidden, report)
        }
    }

    /**
     * Reads the catalogue before deleting the rows of the packages this run hid, keeps those rows
     * for hydration, then refreshes once. Rows of packages that stayed visible, or that are not
     * installed, remain in the provider. The snapshot is what a daemon-led hydrate returns from
     * `mdm.apps` until the App rebuilds the rows.
     */
    private fun deleteCatalogue(hidden: Set<String>, report: LifecycleReport) {
        val rows = try {
            runtime.mdmCatalog.queryAll()
        } catch (failure: Exception) {
            report.record("mdm_rows", "read the MDM catalogue", failure)
            return
        }
        val selected = catalogueRowsToDelete(rows, hidden)
        // Keep the self row that is about to leave the provider: a daemon-led hydrate restores
        // tekit from this cache before the App can write its own row.
        selected.firstOrNull { it.packageName == Endpoints.APP_PACKAGE }?.let {
            runtime.selfRow = it
        }
        // A retry after a partially completed cleanup must not replace a good snapshot with the
        // now-empty provider; keep both when the provider still has rows.
        val previous = runtime.mdmCatalog.retainedCatalogue()
        if (previous == null || selected.isNotEmpty()) {
            runtime.mdmCatalog.retainCatalogue((previous.orEmpty() + selected).distinct())
        }
        try {
            HydrationCatalogueFile.write(runtime.mdmCatalog.retainedCatalogue().orEmpty())
        } catch (failure: Exception) {
            report.record("mdm_snapshot", "write the hydration catalogue", failure)
            Log.w(TAG, "hydration catalogue write failed: ${failure.describe()}", failure)
            // Keep the provider rows: a restarted hydrate daemon must still be able to read them.
            return
        }
        for (packageName in selected.map { it.packageName }.distinct()) {
            try {
                runtime.mdmCatalog.delete(packageName)
            } catch (failure: Exception) {
                report.record("mdm_rows", "delete the MDM row of $packageName", failure)
            }
        }
        attempt(report, "mdm_refresh", "refresh the MDM catalogue") {
            runtime.mdmCatalog.sendRefreshBroadcast(runtime.system)
        }
        if (Endpoints.APP_PACKAGE in hidden) {
            runtime.markSelfUnregistered()
        }
    }

    /**
     * Hides [packageName] when it is installed. Returns true only when the package is hidden by the
     * end of the call (newly hidden or already hidden); a failed hide returns false so the caller
     * keeps its catalogue row.
     */
    private fun hidePackage(packages: Packages, packageName: String, report: LifecycleReport): Boolean {
        return try {
            if (packages.installedPackageInfo(packageName) == null) {
                return false
            }
            if (!packages.isApplicationHidden(packageName)) {
                packages.setApplicationHidden(packageName, true)
            }
            true
        } catch (failure: Exception) {
            report.record("hide_packages", "hide $packageName", failure)
            Log.w(TAG, "hide $packageName failed: ${failure.describe()}", failure)
            false
        }
    }

    private inline fun attempt(
        report: LifecycleReport,
        step: String,
        what: String,
        block: () -> Unit,
    ) {
        try {
            block()
        } catch (failure: Exception) {
            report.record(step, what, failure)
            Log.w(TAG, "$step: $what failed: ${failure.describe()}", failure)
        }
    }

    private companion object {
        const val TAG = "tekit-daemon-dehydrate"
    }
}

/**
 * The catalogue rows dehydrate may delete: only rows of packages the run left hidden. Every other
 * row belongs to a package that stayed visible or is not installed and keeps it.
 */
internal fun catalogueRowsToDelete(rows: List<MdmRow>, hidden: Set<String>): List<MdmRow> =
    rows.filter { row -> row.packageName.isNotBlank() && row.packageName in hidden }
