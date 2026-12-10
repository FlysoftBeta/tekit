package app.tekit.daemon.core

import app.tekit.protocol.AppListChangeKey
import app.tekit.protocol.AppListPlanEntry
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmAppRow
import app.tekit.protocol.MdmReconcileResult
import app.tekit.protocol.RpcException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The single gatekeeper of tekit's rows in the mdmservice application catalogue. Every mutation is
 * expressed in terms of the owned-app set and goes through [ServiceAppInfoStore], so every write is
 * made by mdmservice's own UID through its provider.
 *
 * Every operation reads, plans and writes under one lock, so no two plans are computed from the same
 * snapshot and no write lands between another operation's read and its write. tekit's own row is
 * always ensured by the operations that rebuild the table's owned rows, and never deleted.
 */
internal class OwnedAppStore(private val catalogue: ServiceAppInfoStore) {
    private val mutex = Mutex()

    /** What one write changed: the rows inserted, updated and deleted, and the table size afterwards. */
    internal class Written(val inserted: Int, val updated: Int, val deleted: Int, val rows: Int)

    /** The catalogue at one moment, read under the lock. */
    private class Snapshot(val rows: List<MdmAppRow>) {
        /**
         * The existing entry whose display fields an owned row borrows. [exclude] is the row's own
         * package, so a re-install does not borrow from its own stale row.
         */
        fun borrow(exclude: String): MdmAppRow? = rows
            .filter { it.packageName != exclude && it.packageName != Endpoints.APP_PACKAGE && it.name.isNotBlank() }
            .randomOrNull()

        /** tekit's own owned row, built fresh from the active release and a borrowed identity. */
        fun selfRow(): MdmAppRow = SelfRecord.ownedRow(OwnedApp.Self.baseRow(), borrow(Endpoints.APP_PACKAGE))
    }

    /** Asserts one owned app's row (update-or-insert) with a borrowed display identity and `APP_TYPE` 2. */
    suspend fun assert(app: OwnedApp) {
        if (app.packageName.isBlank()) {
            throw RpcException(ErrorCode.BAD_REQUEST, "the app record has no package name")
        }
        locked { snapshot ->
            val row = SelfRecord.ownedRow(app.baseRow(), snapshot.borrow(app.packageName))
            write(SyncPlan.upsert(snapshot.rows, row))
        }
    }

    /** Removes an owned app's row. tekit's own row cannot be removed here. */
    suspend fun forget(packageName: String) {
        if (packageName.isBlank()) {
            throw RpcException(ErrorCode.BAD_REQUEST, "the package name is blank")
        }
        if (packageName == Endpoints.APP_PACKAGE) {
            throw RpcException(ErrorCode.BAD_REQUEST, "tekit's own MDM record cannot be removed")
        }
        mutex.withLock {
            catalogue.session { deleteByPkg(packageName) }
        }
    }

    /** Uninstalling tekit: deletes the rows of [packages] and tekit's own row. Other rows are left alone. */
    suspend fun clear(packages: Collection<String>) {
        val owned = (packages.filter { it.isNotBlank() } + Endpoints.APP_PACKAGE).distinct()
        mutex.withLock {
            catalogue.session {
                for (packageName in owned) deleteByPkg(packageName)
            }
        }
    }

    /**
     * Startup reconcile: deletes every row whose package is in [scope] but not in [managed] (tekit's
     * own row excepted) and re-asserts tekit's own row. Rows outside [scope] are the OEM's and are
     * never touched. Managed rows are kept but not rewritten (teksystemd has no authoritative data for
     * third-party apps), so a managed package without a row is reported in [MdmReconcileResult.missing]
     * instead.
     */
    suspend fun reconcile(scope: Set<String>, managed: Set<String>): MdmReconcileResult = locked { snapshot ->
        val written = write(SyncPlan.reconcile(snapshot.rows, scope, managed, snapshot.selfRow()))
        val present = snapshot.rows.mapTo(HashSet()) { it.packageName }
        MdmReconcileResult(
            deleted = written.deleted,
            rows = written.rows,
            missing = managed.filter { it !in present }.sorted(),
        )
    }

    /** The changes the application list [desired] would make, for review; nothing is written. */
    suspend fun previewAppList(desired: List<MdmAppRow>, keep: Set<String>): List<AppListPlanEntry> =
        locked { snapshot ->
            AppListPreview.entries(snapshot.rows, appListPlan(snapshot, desired, keep))
        }

    /** Writes the [selected] changes of the application list [desired], planned against the current rows. */
    suspend fun applyAppList(
        desired: List<MdmAppRow>,
        keep: Set<String>,
        selected: Set<AppListChangeKey>,
    ): Written = locked { snapshot ->
        write(appListPlan(snapshot, desired, keep).only(selected))
    }

    private fun appListPlan(snapshot: Snapshot, desired: List<MdmAppRow>, keep: Set<String>): SyncPlan =
        SyncPlan.compute(snapshot.rows, desired, snapshot.selfRow(), keep)

    private suspend fun <T> locked(block: suspend ServiceAppInfoStore.Session.(Snapshot) -> T): T =
        mutex.withLock {
            catalogue.session {
                this.block(Snapshot(queryAll()))
            }
        }

    /**
     * Applies [plan] as deletes, then updates, inserts and the ensured row. An update that matches no
     * row inserts it, so the write is idempotent when the table changed under the plan.
     */
    private fun ServiceAppInfoStore.Session.write(plan: SyncPlan): Written {
        var deleted = 0
        for (packageName in plan.deletePackages) {
            deleted += deleteByPkg(packageName)
        }
        for (row in plan.updateRows) {
            if (updateByPkg(row.packageName, row) == 0) insert(row)
        }
        for (row in plan.insertRows) {
            insert(row)
        }
        plan.ensureRow?.let { ensure(it) }
        return Written(
            inserted = plan.insertRows.size,
            updated = plan.updateRows.size,
            deleted = deleted,
            rows = queryAll().size,
        )
    }

    /** Inserts [row] when missing and updates it when it differs from what the catalogue holds. */
    private fun ServiceAppInfoStore.Session.ensure(row: MdmAppRow) {
        val existing = queryByPkg(row.packageName)
        when {
            existing == null -> insert(row)
            existing != row -> updateByPkg(row.packageName, row)
        }
    }
}
