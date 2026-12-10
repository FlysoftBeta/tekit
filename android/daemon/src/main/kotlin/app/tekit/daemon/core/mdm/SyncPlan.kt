package app.tekit.daemon.core.mdm

import app.tekit.daemon.helper.SyncParams
import app.tekit.protocol.AppListChange
import app.tekit.protocol.AppListChangeKey
import app.tekit.protocol.MdmAppRow

/**
 * The incremental change applied to one MDM database. Rows are matched by `PACKAGE_NAME`; rows
 * that are not rewritten keep their `_id`. [ensureRow] (tekit's own record) is never deleted and is
 * always re-asserted.
 */
internal data class SyncPlan(
    val deletePackages: List<String> = emptyList(),
    val updateRows: List<MdmAppRow> = emptyList(),
    val insertRows: List<MdmAppRow> = emptyList(),
    val ensureRow: MdmAppRow? = null,
    /** Packages to hide / un-hide in `HIDE_APP_DB` within the same transaction (store database only). */
    val hidePackages: List<String> = emptyList(),
    val unhidePackages: List<String> = emptyList(),
) {
    /** This plan restricted to the [selected] changes; [ensureRow] and the hide lists are kept. */
    fun only(selected: Set<AppListChangeKey>): SyncPlan = copy(
        deletePackages = deletePackages.filter { AppListChangeKey(it, AppListChange.DELETE) in selected },
        updateRows = updateRows.filter { AppListChangeKey(it.packageName, AppListChange.UPDATE) in selected },
        insertRows = insertRows.filter { AppListChangeKey(it.packageName, AppListChange.INSERT) in selected },
    )

    fun toParams(): SyncParams = SyncParams(
        deletePackages = deletePackages,
        updateRows = updateRows,
        insertRows = insertRows,
        ensureRow = ensureRow,
        hidePackages = hidePackages,
        unhidePackages = unhidePackages,
    )

    companion object {
        /**
         * The application-list plan from [current] to [desired]: missing packages are inserted,
         * packages whose [MdmAppRow.listChanges] are not empty are updated, and packages absent
         * from [desired] are deleted unless they are [keepPackages] or [ensureRow]'s package.
         */
        fun compute(
            current: List<MdmAppRow>,
            desired: List<MdmAppRow>,
            ensureRow: MdmAppRow? = null,
            keepPackages: Set<String> = emptySet(),
        ): SyncPlan {
            val desiredByPackage = desired.associateBy { it.packageName }
            val currentByPackage = current.associateBy { it.packageName }
            val protectedPackage = ensureRow?.packageName
            val deleted = current.mapNotNull { row ->
                row.packageName.takeIf {
                    it.isNotEmpty() && it != protectedPackage && it !in keepPackages && it !in desiredByPackage
                }
            }.distinct()
            val updates = mutableListOf<MdmAppRow>()
            val inserts = mutableListOf<MdmAppRow>()
            for (row in desired) {
                val existing = currentByPackage[row.packageName]
                when {
                    existing == null -> inserts += row
                    MdmAppRow.listChanges(existing, row).isNotEmpty() -> updates += row
                }
            }
            return SyncPlan(deleted, updates, inserts, ensureRow)
        }

        /**
         * The startup reconcile plan for one database: delete every row whose package is in [scope]
         * but no longer in [keep], except [ensureRow]'s own package, and re-assert [ensureRow].
         * Rows outside [scope] are tekit's ownership boundary and are never touched; managed rows in
         * [keep] are left as they are (teksystemd has no authoritative data to rewrite them).
         */
        fun reconcile(
            current: List<MdmAppRow>,
            scope: Set<String>,
            keep: Set<String>,
            ensureRow: MdmAppRow,
        ): SyncPlan {
            val deletable = current.mapNotNull { row ->
                row.packageName.takeIf {
                    it.isNotEmpty() && it != ensureRow.packageName && it in scope && it !in keep
                }
            }.distinct()
            return SyncPlan(deletePackages = deletable, ensureRow = ensureRow)
        }

        /** The plan for asserting a single row, compared on every column, without touching any other package. */
        fun upsert(current: List<MdmAppRow>, row: MdmAppRow): SyncPlan {
            val existing = current.firstOrNull { it.packageName == row.packageName }
            return if (existing == null) {
                SyncPlan(insertRows = listOf(row))
            } else if (existing == row) {
                SyncPlan()
            } else {
                SyncPlan(updateRows = listOf(row))
            }
        }
    }
}
