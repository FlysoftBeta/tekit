package app.tekit.daemon.core

import app.tekit.daemon.helper.SyncReply
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmAppRow
import app.tekit.protocol.MdmReconcileResult
import app.tekit.protocol.RpcException

/**
 * The single gatekeeper of tekit's rows in the two OEM MDM databases. Every mutation is expressed in
 * terms of the owned-app set and preserves one invariant: a row it writes is disguised and hidden,
 * and a row it removes is un-hidden. Callers never see the two databases; this fans out to the two
 * setuid helpers (store and service), writing them sequentially — a failure of the second is
 * IO_ERROR because the first may already be committed, and the per-package plans make a retry
 * idempotent. `HIDE_APP_DB` lives only in the store database and is written in the same transaction
 * as the rows, so an owned row and its hiding never diverge.
 */
internal class OwnedAppStore(private val helpers: HelperClient) {
    /**
     * Asserts one owned app's row (update-or-insert) into both databases and hides it. tekit's own
     * row and every app tekit installs go through the same derivation, so they are written with a
     * borrowed display identity, `APP_TYPE` [MdmAppRow.APP_TYPE_TEKIT] and `SHOW_HIDING=1`, and both
     * are listed in the store's `HIDE_APP_DB` — the row write and the hide are one store transaction.
     */
    suspend fun assert(app: OwnedApp) {
        if (app.packageName.isBlank()) {
            throw RpcException(ErrorCode.BAD_REQUEST, "the app record has no package name")
        }
        val row = SelfRecord.ownedRow(app.baseRow(), borrow(app.packageName))
        syncBoth(
            storePlan = SyncPlan.upsert(rows(MdmDatabase.STORE), row)
                .copy(hidePackages = listOf(app.packageName)),
            servicePlan = SyncPlan.upsert(rows(MdmDatabase.SERVICE), row),
        )
    }

    /** Removes an owned app from both databases and clears its store hiding. tekit's own row cannot be removed. */
    suspend fun forget(packageName: String) {
        if (packageName.isBlank()) {
            throw RpcException(ErrorCode.BAD_REQUEST, "the package name is blank")
        }
        if (packageName == Endpoints.APP_PACKAGE) {
            throw RpcException(ErrorCode.BAD_REQUEST, "tekit's own MDM record cannot be removed")
        }
        syncBoth(
            storePlan = SyncPlan(deletePackages = listOf(packageName), unhidePackages = listOf(packageName)),
            servicePlan = SyncPlan(deletePackages = listOf(packageName)),
        )
    }

    /** tekit's own owned row, built fresh from the active release and a borrowed identity. */
    suspend fun selfRow(): MdmAppRow =
        SelfRecord.ownedRow(OwnedApp.Self.baseRow(), borrow(Endpoints.APP_PACKAGE))

    /** The store plan that re-asserts tekit's own hiding; the self row itself is written by [plan]. */
    fun hideSelfPlan(plan: SyncPlan): SyncPlan = plan.copy(hidePackages = plan.hidePackages + Endpoints.APP_PACKAGE)

    /**
     * Startup reconcile: deletes every row whose package is in [scope] but not in [managed] (tekit's
     * own row excepted), un-hiding each removed owned package, and re-asserts tekit's own row and
     * hiding. Rows outside [scope] are the OEM's and are never touched — including their hiding, so
     * only packages tekit owned are un-hidden. Managed rows are kept but not rewritten (teksystemd has
     * no authoritative data for third-party apps and the whitelist only needs the row to exist), so a
     * managed package missing a row is reported in [MdmReconcileResult.missing] instead.
     */
    suspend fun reconcile(scope: Set<String>, managed: Set<String>): MdmReconcileResult {
        val self = selfRow()
        val storeRows = rows(MdmDatabase.STORE)
        val serviceRows = rows(MdmDatabase.SERVICE)
        val storePlan = SyncPlan.reconcile(storeRows, scope, managed, self)
        val (store, service) = syncBoth(
            storePlan = storePlan.copy(
                hidePackages = listOf(Endpoints.APP_PACKAGE),
                unhidePackages = storePlan.deletePackages,
            ),
            servicePlan = SyncPlan.reconcile(serviceRows, scope, managed, self),
        )
        val storePackages = storeRows.mapTo(HashSet()) { it.packageName }
        val servicePackages = serviceRows.mapTo(HashSet()) { it.packageName }
        val missing = managed.filter { it !in storePackages || it !in servicePackages }.sorted()
        return MdmReconcileResult(
            deleted = store.deleted + service.deleted,
            storeRows = store.total,
            serviceRows = service.total,
            missing = missing,
        )
    }

    suspend fun rows(database: MdmDatabase): List<MdmAppRow> = helpers.listRows(database)

    /**
     * The existing entry whose display fields an owned row borrows. It is chosen once and written to
     * both databases, so the store and the service list the row identically. The store database is
     * preferred because it is the catalogue the OEM store shows. [exclude] is the row's own package,
     * so a re-install does not borrow from its own stale row.
     */
    private suspend fun borrow(exclude: String): MdmAppRow? {
        val store = rows(MdmDatabase.STORE)
        val candidates = if (store.isEmpty()) rows(MdmDatabase.SERVICE) else store
        return candidates
            .filter {
                it.packageName != exclude && it.packageName != Endpoints.APP_PACKAGE && it.name.isNotBlank()
            }
            .randomOrNull()
    }

    /** Applies the same plan to both databases. */
    suspend fun syncBoth(plan: SyncPlan): Pair<SyncReply, SyncReply> = syncBoth(plan, plan)

    /**
     * Applies one plan per database. The second write's failure is IO_ERROR because the first
     * database may already be committed; the plans are incremental, so a retry is idempotent.
     */
    suspend fun syncBoth(storePlan: SyncPlan, servicePlan: SyncPlan): Pair<SyncReply, SyncReply> {
        val store = helpers.sync(MdmDatabase.STORE, storePlan)
        val service = try {
            helpers.sync(MdmDatabase.SERVICE, servicePlan)
        } catch (failure: RpcException) {
            throw RpcException(
                ErrorCode.IO_ERROR,
                "the store database was written but the service database failed: ${failure.message}",
                failure,
            )
        }
        return store to service
    }

    suspend fun setAssistant(system: SystemContext) {
        system.putSecureString("assistant", Endpoints.ASSISTANT_COMPONENT)
    }
}
