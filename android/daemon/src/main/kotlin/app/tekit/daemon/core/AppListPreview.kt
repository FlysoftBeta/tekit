package app.tekit.daemon.core

import app.tekit.protocol.AppListChange
import app.tekit.protocol.AppListDatabase
import app.tekit.protocol.AppListPlanEntry
import app.tekit.protocol.AppListVersion
import app.tekit.protocol.MdmAppRow

/** The current rows of one database and the plan computed for it. */
internal data class DatabasePlan(
    val database: AppListDatabase,
    val current: List<MdmAppRow>,
    val plan: SyncPlan,
)

/**
 * Merges the per-database plans into the entries the App shows for review: one entry per package
 * and change, listing the databases it applies to. Entries are ordered insert, update, delete and
 * then by package name.
 */
internal object AppListPreview {
    fun entries(plans: List<DatabasePlan>): List<AppListPlanEntry> {
        val merged = LinkedHashMap<Pair<String, AppListChange>, AppListPlanEntry>()
        for ((database, current, plan) in plans) {
            val currentByPackage = current.associateBy { it.packageName }
            fun add(packageName: String, change: AppListChange, entry: () -> AppListPlanEntry) {
                val key = packageName to change
                val existing = merged[key]
                merged[key] = existing?.copy(databases = existing.databases + database) ?: entry()
            }
            for (row in plan.insertRows) {
                add(row.packageName, AppListChange.INSERT) {
                    AppListPlanEntry(
                        packageName = row.packageName,
                        change = AppListChange.INSERT,
                        name = row.name,
                        current = null,
                        incoming = row.version(),
                        databases = listOf(database),
                    )
                }
            }
            for (row in plan.updateRows) {
                add(row.packageName, AppListChange.UPDATE) {
                    AppListPlanEntry(
                        packageName = row.packageName,
                        change = AppListChange.UPDATE,
                        name = row.name,
                        current = currentByPackage[row.packageName]?.version(),
                        incoming = row.version(),
                        databases = listOf(database),
                    )
                }
            }
            for (packageName in plan.deletePackages) {
                add(packageName, AppListChange.DELETE) {
                    val row = currentByPackage[packageName]
                    AppListPlanEntry(
                        packageName = packageName,
                        change = AppListChange.DELETE,
                        name = row?.name?.ifBlank { packageName } ?: packageName,
                        current = row?.version(),
                        incoming = null,
                        databases = listOf(database),
                    )
                }
            }
        }
        return merged.values.sortedWith(compareBy({ it.change.ordinal }, { it.packageName }))
    }

    private fun MdmAppRow.version() = AppListVersion(versionName, versionCode)
}
