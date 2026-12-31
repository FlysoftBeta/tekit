package app.tekit.catalog

import android.content.pm.PackageManager
import android.util.Log
import app.tekit.ProductRuntime
import app.tekit.client.DaemonSession
import app.tekit.install.ClaimedPackage
import app.tekit.install.InstallClaimSettlement
import app.tekit.install.PackageOperations
import app.tekit.install.PendingInstalls
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmReconcileParams
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import app.tekit.state.AppState

/** Reconciles managed-package records against the installed packages and the attached catalogue. */
internal object CatalogueReconciliation {
    private const val TAG = "CatalogueReconciliation"

    /**
     * Settles the persisted install claims, then reconciles the OEM catalogue for the packages
     * tekit manages. Runs after the policy and permission steps of the handshake.
     *
     * The daemon deletes the rows of packages in `scope` that are not managed, never tekit's own
     * row, and reports managed packages without a row as `missing`. On success the local scope
     * collapses to the managed packages plus the claims that are still open; managed packages are
     * never dropped here. Returns the message to report for missing rows.
     */
    suspend fun reconcile(runtime: ProductRuntime, session: DaemonSession): String? =
        PackageOperations.withLock {
            val daemon = session.daemon
            if (!runtime.isCurrentAndNormal(daemon)) return@withLock null
            settleInstallClaims(runtime)
            val state = runtime.state
            // An open claim's row is not an orphan: its install may still commit, and mdmservice
            // uninstalls a package whose row is missing. Only settled scope packages are deletable.
            val openClaims = state.installClaims.mapTo(HashSet()) { it.packageName }
            val result = try {
                session.call(
                    Methods.MdmReconcile,
                    MdmReconcileParams(
                        scope = state.mdmScope.filterNot { it in openClaims }.distinct(),
                        managed = state.managedApps.distinct(),
                    ),
                )
            } catch (failure: RpcException) {
                if (failure.code == ErrorCode.UNKNOWN_METHOD) return@withLock null
                if (state.mdmScope.isNotEmpty() || state.managedApps.isNotEmpty() || state.installClaims.isNotEmpty()) {
                    throw failure
                }
                Log.w(TAG, "mdm.reconcile is unavailable: ${failure.describe()}")
                return@withLock null
            }
            if (!runtime.isCurrentAndNormal(daemon)) return@withLock null
            val beforeCollapse = runtime.state
            if (beforeCollapse.collapsedMdmScope() != beforeCollapse.mdmScope) {
                runtime.persistState { current -> current.copy(mdmScope = current.collapsedMdmScope()) }
            }
            Log.i(
                TAG,
                "mdm.reconcile: deleted ${result.deleted}, rows ${result.rows}, " +
                    "missing ${result.missing.size}",
            )
            if (result.missing.isEmpty()) null
            else "MDM 目录缺少已管理应用：${result.missing.joinToString("、")}"
        }

    /** Applies the local claim settlement; the reconcile call then works from the settled state. */
    private fun settleInstallClaims(runtime: ProductRuntime) {
        val settlement = InstallClaimSettlement.settle(
            claims = runtime.state.installClaims,
            now = System.currentTimeMillis(),
            installed = { installedVersionOf(runtime, it) },
        )
        if (settlement.settled.isEmpty()) return
        try {
            runtime.persistState { state ->
                state.copy(
                    managedApps = state.managedApps.withPackages(settlement.managed),
                    installClaims = state.installClaims.filterNot { it in settlement.settled },
                )
            }
        } catch (failure: RuntimeException) {
            runtime.reportError("保存安装结算结果失败：${failure.describe()}")
            return
        }
        settlement.settled.forEach { PendingInstalls.remove(it.packageName) }
        settlement.managed.forEach(PendingInstalls::remove)
    }

    private fun installedVersionOf(runtime: ProductRuntime, packageName: String): ClaimedPackage =
        try {
            @Suppress("DEPRECATION")
            val info = runtime.appContext.packageManager.getPackageInfo(packageName, 0)
            ClaimedPackage.Installed(info.longVersionCode.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        } catch (failure: PackageManager.NameNotFoundException) {
            ClaimedPackage.Missing
        } catch (failure: RuntimeException) {
            Log.w(TAG, "could not read the installed version of $packageName: ${failure.describe()}")
            ClaimedPackage.Unknown
        }

    private fun List<String>.withPackages(packages: List<String>): List<String> {
        val additions = packages.filter { it.isNotBlank() && it !in this }
        return if (additions.isEmpty()) this else this + additions
    }

    /** The MDM scope after a successful reconcile: every managed package plus every open claim. */
    private fun AppState.collapsedMdmScope(): List<String> =
        (managedApps + installClaims.map { it.packageName })
            .map(String::trim)
            .filter(String::isNotEmpty)
            .distinct()
}
