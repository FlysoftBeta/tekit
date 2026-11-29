package app.tekit.daemon.core

import app.tekit.daemon.helper.SyncParams
import app.tekit.protocol.AppListChange
import app.tekit.protocol.AppListChangeKey
import app.tekit.protocol.MdmAppRow

/**
 * The incremental change that turns the rows one MDM database currently has into the desired rows.
 * Rows are compared by `PACKAGE_NAME` and by value, so equal rows are not rewritten and their
 * `_id` stays stable; [ensureRow] (tekit's own record) is never deleted and is always re-asserted.
 * [compute] also never deletes the packages it is told to keep.
 */
internal data class SyncPlan(
    val deletePackages: List<String> = emptyList(),
    val updateRows: List<MdmAppRow> = emptyList(),
    val insertRows: List<MdmAppRow> = emptyList(),
    val ensureRow: MdmAppRow? = null,
) {
    /** This plan restricted to the [selected] changes; [ensureRow] is kept. */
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
    )

    companion object {
        /**
         * Computes the plan that turns [current] into [desired]. Rows of [keepPackages] and of
         * [ensureRow]'s package are never deleted; [desired] still updates them.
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
                    !MdmAppRow.sameValues(existing, row) -> updates += row
                }
            }
            return SyncPlan(deleted, updates, inserts, ensureRow)
        }

        /** The plan for asserting a single row without touching any other package. */
        fun upsert(current: List<MdmAppRow>, row: MdmAppRow): SyncPlan {
            val existing = current.firstOrNull { it.packageName == row.packageName }
            return if (existing == null) {
                SyncPlan(insertRows = listOf(row))
            } else if (MdmAppRow.sameValues(existing, row)) {
                SyncPlan()
            } else {
                SyncPlan(updateRows = listOf(row))
            }
        }
    }
}
