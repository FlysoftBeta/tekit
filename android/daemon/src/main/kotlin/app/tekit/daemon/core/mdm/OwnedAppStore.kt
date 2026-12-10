package app.tekit.daemon.core.mdm

import app.tekit.daemon.core.deploy.SelfRecord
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
 * always ensured by the operations that rebuild the catalogue's owned rows, and never deleted.
 *
 * The provider applies one row per call, so a batch is not one transaction. A failure is reported and
 * the per-package plans make a retry idempotent, but a batch that failed halfway is partially applied.
 */
internal class OwnedAppStore(private val catalogue: ServiceAppInfoStore) {
    private val mutex = Mutex()

    /** What one write changed: the rows inserted, updated and deleted, and the catalogue size afterwards. */
    internal class Written(val inserted: Int, val updated: Int, val deleted: Int, val rows: Int)

    /** The catalogue at one moment, read under the lock. */
    private class Snapshot(val rows: List<MdmAppRow>) {
        /**
         * The existing entry whose display fields an owned row borrows. It is chosen once, so a
         * single operation writes the same identity. [exclude] is the row's own package, so a
         * re-install does not borrow from its own stale row.
         */
        fun borrow(exclude: String): MdmAppRow? = rows
            .filter {
                it.packageName != exclude && it.packageName != Endpoints.APP_PACKAGE && it.name.isNotBlank()
            }
            .randomOrNull()

        /** tekit's own owned row, built fresh from the active release and a borrowed identity. */
        fun selfRow(): MdmAppRow = SelfRecord.ownedRow(OwnedApp.Self.baseRow(), borrow(Endpoints.APP_PACKAGE))
    }

    /**
     * Asserts one owned app's row (update-or-insert). tekit's own row and every app tekit installs go
     * through the same derivation, so they are written with a borrowed display identity.
     */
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

    /**
     * Uninstalling tekit: deletes the rows of [packages] and tekit's own row. Rows of other packages
     * are left untouched.
     */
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
     * third-party apps), so a managed package without a row is reported in
     * [MdmReconcileResult.missing] instead.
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
            val plan = SyncPlan.compute(snapshot.rows, desired, snapshot.selfRow(), keep)
            AppListPreview.entries(snapshot.rows, plan)
        }

    /** Writes the [selected] changes of the application list [desired], planned against the current rows. */
    suspend fun applyAppList(
        desired: List<MdmAppRow>,
        keep: Set<String>,
        selected: Set<AppListChangeKey>,
    ): Written = locked { snapshot ->
        val plan = SyncPlan.compute(snapshot.rows, desired, snapshot.selfRow(), keep)
        write(plan.only(selected))
    }

    private suspend fun <T> locked(block: suspend ServiceAppInfoStore.Session.(Snapshot) -> T): T =
        mutex.withLock {
            catalogue.session {
                this.block(Snapshot(queryAll()))
            }
        }

    /**
     * Applies [plan] as deletes, updates, inserts and the ensured row. An update that matches no row
     * inserts it, so the write is idempotent when the catalogue changed under the plan.
     */
    private fun ServiceAppInfoStore.Session.write(plan: SyncPlan): Written {
        var deleted = 0
        for (packageName in plan.deletePackages) {
            deleted += deleteByPkg(packageName)
        }
        var inserted = 0
        var updated = 0
        for (row in plan.updateRows) {
            val changed = updateByPkg(row.packageName, row)
            if (changed == 0 && queryByPkg(row.packageName) == null) {
                insert(row)
                inserted++
            } else {
                updated += changed
            }
        }
        for (row in plan.insertRows) {
            if (queryByPkg(row.packageName) == null) {
                insert(row)
                inserted++
            } else {
                updated += updateByPkg(row.packageName, row)
            }
        }
        plan.ensureRow?.let { row ->
            val existing = queryByPkg(row.packageName)
            when {
                existing == null -> {
                    insert(row)
                    inserted++
                }
                existing != row -> {
                    updateByPkg(row.packageName, row)
                    updated++
                }
            }
        }
        return Written(inserted = inserted, updated = updated, deleted = deleted, rows = count())
    }
}
