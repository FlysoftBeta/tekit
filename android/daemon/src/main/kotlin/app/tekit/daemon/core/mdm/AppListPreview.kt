package app.tekit.daemon.core.mdm

import app.tekit.protocol.AppListChange
import app.tekit.protocol.AppListPlanEntry
import app.tekit.protocol.AppListVersion
import app.tekit.protocol.MdmAppRow

/**
 * Turns one catalogue plan into the entries the App shows for review: one entry per package and
 * change, ordered insert, update, delete and then by package name.
 */
internal object AppListPreview {
    fun entries(current: List<MdmAppRow>, plan: SyncPlan): List<AppListPlanEntry> {
        val currentByPackage = current.associateBy { it.packageName }
        val entries = ArrayList<AppListPlanEntry>()
        for (row in plan.insertRows) {
            entries += AppListPlanEntry(
                packageName = row.packageName,
                change = AppListChange.INSERT,
                name = row.name,
                current = null,
                incoming = row.version(),
                fields = emptyList(),
            )
        }
        for (row in plan.updateRows) {
            val existing = currentByPackage[row.packageName]
            entries += AppListPlanEntry(
                packageName = row.packageName,
                change = AppListChange.UPDATE,
                name = row.name,
                current = existing?.version(),
                incoming = row.version(),
                fields = existing?.let { MdmAppRow.listChanges(it, row) }.orEmpty(),
            )
        }
        for (packageName in plan.deletePackages) {
            val row = currentByPackage[packageName]
            entries += AppListPlanEntry(
                packageName = packageName,
                change = AppListChange.DELETE,
                name = row?.name?.ifBlank { packageName } ?: packageName,
                current = row?.version(),
                incoming = null,
                fields = emptyList(),
            )
        }
        return entries.sortedWith(compareBy({ it.change.ordinal }, { it.packageName }))
    }

    private fun MdmAppRow.version() = AppListVersion(versionName, versionCode)
}
