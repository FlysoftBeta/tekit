package app.tekit.daemon.core.mdm

import app.tekit.daemon.core.deploy.SelfRecord
import app.tekit.daemon.helper.HelperClient
import app.tekit.daemon.helper.SyncReply
import app.tekit.protocol.AppListChangeKey
import app.tekit.protocol.AppListDatabase
import app.tekit.protocol.AppListPlanEntry
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmAppRow
import app.tekit.protocol.MdmReconcileResult
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The single gatekeeper of tekit's rows in the two OEM MDM databases. Every mutation is expressed in
 * terms of the owned-app set and preserves one invariant: a row it writes is disguised and hidden,
 * and a row it removes is un-hidden. Callers never see the two databases; this fans out to the two
 * setuid helpers (store and service), writing them sequentially — a failure of the second is
 * IO_ERROR because the first may already be committed, and the per-package plans make a retry
 * idempotent. `HIDE_APP_DB` lives only in the store database and is written in the same transaction
 * as the rows, so an owned row and its hiding never diverge.
 *
 * Every operation reads, plans and writes under one lock, so no two plans are computed from the
 * same snapshot and no write lands between another operation's read and its write.
 */
internal class OwnedAppStore(private val helpers: HelperClient) {
    private val mutex = Mutex()

    /** The rows of both databases at one moment, read under the lock. */
    private class Snapshot(val store: List<MdmAppRow>, val service: List<MdmAppRow>) {
        /**
         * The existing entry whose display fields an owned row borrows. It is chosen once and
         * written to both databases, so the store and the service list the row identically. The
         * store database is preferred because it is the catalogue the OEM store shows. [exclude]
         * is the row's own package, so a re-install does not borrow from its own stale row.
         */
        fun borrow(exclude: String): MdmAppRow? = store.ifEmpty { service }
            .filter {
                it.packageName != exclude && it.packageName != Endpoints.APP_PACKAGE && it.name.isNotBlank()
            }
            .randomOrNull()

        /** tekit's own owned row, built fresh from the active release and a borrowed identity. */
        fun selfRow(): MdmAppRow = SelfRecord.ownedRow(OwnedApp.Self.baseRow(), borrow(Endpoints.APP_PACKAGE))
    }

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
        locked { snapshot ->
            val row = SelfRecord.ownedRow(app.baseRow(), snapshot.borrow(app.packageName))
            syncBoth(
                storePlan = SyncPlan.upsert(snapshot.store, row).copy(hidePackages = listOf(app.packageName)),
                servicePlan = SyncPlan.upsert(snapshot.service, row),
            )
        }
    }

    /** Removes an owned app from both databases and clears its store hiding. tekit's own row cannot be removed. */
    suspend fun forget(packageName: String) {
        if (packageName.isBlank()) {
            throw RpcException(ErrorCode.BAD_REQUEST, "the package name is blank")
        }
        if (packageName == Endpoints.APP_PACKAGE) {
            throw RpcException(ErrorCode.BAD_REQUEST, "tekit's own MDM record cannot be removed")
        }
        mutex.withLock {
            syncBoth(
                storePlan = SyncPlan(deletePackages = listOf(packageName), unhidePackages = listOf(packageName)),
                servicePlan = SyncPlan(deletePackages = listOf(packageName)),
            )
        }
    }

    /**
     * Uninstalling tekit: deletes the rows of [packages] and tekit's own row from both databases and
     * clears their store hiding. Rows of other packages are left untouched.
     */
    suspend fun clear(packages: Collection<String>) {
        val owned = (packages.filter { it.isNotBlank() } + Endpoints.APP_PACKAGE).distinct()
        mutex.withLock {
            syncBoth(
                storePlan = SyncPlan(deletePackages = owned, unhidePackages = owned),
                servicePlan = SyncPlan(deletePackages = owned),
            )
        }
    }

    /**
     * Startup reconcile: deletes every row whose package is in [scope] but not in [managed] (tekit's
     * own row excepted), un-hiding each removed owned package, and re-asserts tekit's own row and
     * hiding. Rows outside [scope] are the OEM's and are never touched — including their hiding, so
     * only packages tekit owned are un-hidden. Managed rows are kept but not rewritten (teksystemd has
     * no authoritative data for third-party apps and the whitelist only needs the row to exist), so a
     * managed package missing a row is reported in [MdmReconcileResult.missing] instead.
     */
    suspend fun reconcile(scope: Set<String>, managed: Set<String>): MdmReconcileResult = locked { snapshot ->
        val self = snapshot.selfRow()
        val storePlan = SyncPlan.reconcile(snapshot.store, scope, managed, self)
        val (store, service) = syncBoth(
            storePlan = storePlan.copy(
                hidePackages = listOf(Endpoints.APP_PACKAGE),
                unhidePackages = storePlan.deletePackages,
            ),
            servicePlan = SyncPlan.reconcile(snapshot.service, scope, managed, self),
        )
        val storePackages = snapshot.store.mapTo(HashSet()) { it.packageName }
        val servicePackages = snapshot.service.mapTo(HashSet()) { it.packageName }
        val missing = managed.filter { it !in storePackages || it !in servicePackages }.sorted()
        MdmReconcileResult(
            deleted = store.deleted + service.deleted,
            storeRows = store.total,
            serviceRows = service.total,
            missing = missing,
        )
    }

    /** The changes the application list [desired] would make, for review; nothing is written. */
    suspend fun previewAppList(desired: List<MdmAppRow>, keep: Set<String>): List<AppListPlanEntry> =
        locked { snapshot -> AppListPreview.entries(appListPlans(snapshot, desired, keep)) }

    /**
     * Writes the [selected] changes of the application list [desired], planned against the rows as
     * they are now. tekit's own row is ensured and hidden in the same store transaction.
     */
    suspend fun applyAppList(
        desired: List<MdmAppRow>,
        keep: Set<String>,
        selected: Set<AppListChangeKey>,
    ): Pair<SyncReply, SyncReply> = locked { snapshot ->
        val (store, service) = appListPlans(snapshot, desired, keep).map { it.plan.only(selected) }
        syncBoth(store.copy(hidePackages = store.hidePackages + Endpoints.APP_PACKAGE), service)
    }

    private fun appListPlans(snapshot: Snapshot, desired: List<MdmAppRow>, keep: Set<String>): List<DatabasePlan> {
        val self = snapshot.selfRow()
        return listOf(
            DatabasePlan(AppListDatabase.STORE, snapshot.store, SyncPlan.compute(snapshot.store, desired, self, keep)),
            DatabasePlan(
                AppListDatabase.SERVICE,
                snapshot.service,
                SyncPlan.compute(snapshot.service, desired, self, keep),
            ),
        )
    }

    private suspend fun <T> locked(block: suspend (Snapshot) -> T): T = mutex.withLock {
        block(Snapshot(helpers.listRows(MdmDatabase.STORE), helpers.listRows(MdmDatabase.SERVICE)))
    }

    /**
     * Applies one plan per database. The second write's failure is IO_ERROR because the first
     * database may already be committed; the plans are incremental, so a retry is idempotent.
     */
    private suspend fun syncBoth(storePlan: SyncPlan, servicePlan: SyncPlan): Pair<SyncReply, SyncReply> {
        val store = helpers.sync(MdmDatabase.STORE, storePlan)
        val service = try {
            helpers.sync(MdmDatabase.SERVICE, servicePlan)
        } catch (failure: RpcException) {
            throw RpcException(
                ErrorCode.IO_ERROR,
                "the store database was written but the service database failed: ${failure.describe()}",
                failure,
            )
        }
        return store to service
    }
}
