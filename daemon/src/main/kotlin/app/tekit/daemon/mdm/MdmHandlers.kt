package app.tekit.daemon.mdm

import app.tekit.daemon.DaemonRuntime
import app.tekit.daemon.AppSession
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Handlers
import app.tekit.protocol.MdmReconcileParams
import app.tekit.protocol.MdmReconcileResult
import app.tekit.protocol.MdmRow
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException

/**
 * The OEM-facing methods: the login state and the catalogue reconcile. Installation, uninstallation
 * and teardown are separate components and register their own methods.
 *
 * Reconcile is driven by the App's `scope` (packages tekit has ever written a row for) and `managed`
 * (packages tekit installed). Because tekit-daemon keeps no catalogue state, it reads the provider,
 * plans the deletes, applies them one row at a time, re-asserts tekit's own row and refreshes the
 * disguises of the scope's existing rows. Rows outside `scope` belong to the OEM and are never
 * touched; a managed package without a row is reported in [MdmReconcileResult.missing].
 * `mdm.refreshDisguise` runs the same disguise refresh without the reconcile deletes.
 */
internal class MdmHandlers(private val runtime: DaemonRuntime) {
    fun register(handlers: Handlers) = with(handlers) {
        on(Methods.IflyLogin) { runtime.iflyLogin.read() }
        on(Methods.MdmReconcile) { params -> reconcile(params) }
        on(Methods.MdmRefreshDisguise) { params -> refreshDisguise(params) }
    }

    private fun reconcile(params: MdmReconcileParams): MdmReconcileResult {
        val session = runtime.session
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "the App is not attached")
        val catalog = runtime.mdmCatalog
        val plan = ReconcilePlan.compute(catalog.queryAll(), params.scope, params.managed)
        var deleted = 0
        for (packageName in plan.deletePackages) {
            deleted += catalog.delete(packageName)
        }
        refreshOwnedRows(session, params)
        return MdmReconcileResult(
            deleted = deleted,
            rows = catalog.queryAll().size,
            missing = plan.missing,
        )
    }

    private fun refreshDisguise(params: MdmReconcileParams) {
        val session = runtime.session
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "the App is not attached")
        refreshOwnedRows(session, params)
    }

    /** Re-disguises self and the existing rows of the App's scope/managed packages. */
    private fun refreshOwnedRows(session: AppSession, params: MdmReconcileParams) {
        runtime.mdmOwned.updateTekitPackages(params.scope + params.managed)
        SelfRegistration.assert(session, runtime.mdmOwned)
        for (packageName in (params.scope + params.managed).distinct()) {
            if (packageName == Endpoints.APP_PACKAGE) {
                continue
            }
            val row = runtime.mdmCatalog.queryByPackage(packageName) ?: continue
            val disguised = runtime.mdmOwned.row(row)
            if (disguised != row) {
                runtime.mdmCatalog.upsert(disguised)
            }
        }
    }
}

/**
 * The pure reconcile plan: which catalogue rows to delete and which managed packages have no row.
 * tekit's own row is never deleted, whatever `scope` says. [missing] is evaluated against the rows
 * the caller read, before the deletes and the self re-assert.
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
