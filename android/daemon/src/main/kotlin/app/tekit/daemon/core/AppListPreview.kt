package app.tekit.daemon.core

import app.tekit.protocol.AppListChange
import app.tekit.protocol.AppListPlanEntry
import app.tekit.protocol.AppListVersion
import app.tekit.protocol.MdmAppRow

/**
 * Turns a plan over the current catalogue into the entries the App shows for review: one entry per
 * change, ordered insert, update, delete and then by package name.
 */
internal object AppListPreview {
    fun entries(current: List<MdmAppRow>, plan: SyncPlan): List<AppListPlanEntry> {
        val currentByPackage = current.associateBy { it.packageName }
        val inserts = plan.insertRows.map { row ->
            AppListPlanEntry(
                packageName = row.packageName,
                change = AppListChange.INSERT,
                name = row.name,
                current = null,
                incoming = row.version(),
                fields = emptyList(),
            )
        }
        val updates = plan.updateRows.map { row ->
            val existing = currentByPackage[row.packageName]
            AppListPlanEntry(
                packageName = row.packageName,
                change = AppListChange.UPDATE,
                name = row.name,
                current = existing?.version(),
                incoming = row.version(),
                fields = existing?.let { MdmAppRow.listChanges(it, row) }.orEmpty(),
            )
        }
        val deletes = plan.deletePackages.map { packageName ->
            val row = currentByPackage[packageName]
            AppListPlanEntry(
                packageName = packageName,
                change = AppListChange.DELETE,
                name = row?.name?.ifBlank { packageName } ?: packageName,
                current = row?.version(),
                incoming = null,
                fields = emptyList(),
            )
        }
        return (inserts + updates + deletes).sortedWith(compareBy({ it.change.ordinal }, { it.packageName }))
    }

    private fun MdmAppRow.version() = AppListVersion(versionName, versionCode)
}
