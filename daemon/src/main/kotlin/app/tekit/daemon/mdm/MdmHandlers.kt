package app.tekit.daemon.mdm

import app.tekit.daemon.DaemonRuntime
import app.tekit.protocol.Endpoints
import app.tekit.protocol.Handlers
import app.tekit.protocol.MdmReconcileParams
import app.tekit.protocol.MdmReconcileResult
import app.tekit.protocol.MdmRow
import app.tekit.protocol.Methods

/**
 * The OEM-facing methods: the login state and the catalogue reconcile. Installation, uninstallation
 * and teardown are separate components and register their own methods.
 *
 * Reconcile is driven by the App's `scope` (packages tekit has ever written a row for) and `managed`
 * (packages tekit installed). Because tekit-daemon keeps no catalogue state, it reads the provider,
 * plans the deletes and applies them one row at a time. Rows outside `scope` belong to the OEM and
 * are never touched; a managed package without a row is reported in
 * [MdmReconcileResult.missing]. Self and owned-row registration is the App's responsibility.
 */
internal class MdmHandlers(private val runtime: DaemonRuntime) {
    fun register(handlers: Handlers) = with(handlers) {
        on(Methods.IflyLogin) { runtime.iflyLogin.read() }
        on(Methods.MdmReconcile) { params -> reconcile(params) }
    }

    private fun reconcile(params: MdmReconcileParams): MdmReconcileResult {
        val catalog = runtime.mdmCatalog
        val plan = ReconcilePlan.compute(catalog.queryAll(), params.scope, params.managed)
        var deleted = 0
        for (packageName in plan.deletePackages) {
            deleted += catalog.delete(packageName)
        }
        return MdmReconcileResult(
            deleted = deleted,
            rows = catalog.queryAll().size,
            missing = plan.missing,
        )
    }
}

/**
 * The pure reconcile plan: which catalogue rows to delete and which managed packages have no row.
 * tekit's own row is never deleted, whatever `scope` says. [missing] is evaluated against the rows
 * the caller read, before the deletes.
 */
internal data class ReconcilePlan(
    val deletePackages: List<String>,
    val missing: List<String>,
) {
    companion object {
        fun compute(
            rows: List<MdmRow>,
            scope: Collection<String>,
            managed: Collection<String>,
        ): ReconcilePlan {
            val managedPackages = managed.filter { it.isNotBlank() }.toSet()
            val present = rows.mapTo(HashSet()) { it.packageName }
            val deletePackages = scope.asSequence()
                .filter { it.isNotBlank() }
                .distinct()
                .filter { it in present }
                .filter { it !in managedPackages && it != Endpoints.APP_PACKAGE }
                .toList()
            val missing = managedPackages.filter { it !in present }.sorted()
            return ReconcilePlan(deletePackages = deletePackages, missing = missing)
        }
    }
}
