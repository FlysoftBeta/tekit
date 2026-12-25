package app.tekit.daemon.mdm

import app.tekit.protocol.AppListChange
import app.tekit.protocol.AppListEntry
import app.tekit.protocol.AppListField
import app.tekit.protocol.AppListFieldChange
import app.tekit.protocol.AppListPayload
import app.tekit.protocol.AppListPlan
import app.tekit.protocol.AppListPlanEntry
import app.tekit.protocol.AppListVersion
import app.tekit.protocol.Endpoints
import app.tekit.protocol.MdmRow

/**
 * The pure application-list plan: what the uploaded list would change in the current catalogue.
 *
 * Missing packages are inserted and packages whose [name][MdmRow.name] or
 * [versionCode][MdmRow.versionCode] differ are updated; no other column makes an update, although an
 * update writes the whole incoming row. Every current package absent from the upload, not named in
 * `keepPackages` and not tekit itself is a deletion candidate; the App's review decides whether the
 * deletion is applied. The catalogue is the mdmservice application store, so a deletion removes the
 * store entry, not an installed package.
 *
 * tekit's own row never appears in the plan: the apply path re-asserts it separately, so a catalogue
 * list can neither overwrite nor delete it. Entries are sorted by package name; the caller's choice
 * of change per package is therefore stable too.
 */
internal object AppListPlanner {
    fun compute(
        current: List<MdmRow>,
        payload: AppListPayload,
        selfRow: MdmRow,
        tekitPackages: Set<String> = emptySet(),
    ): AppListPlan {
        val selfPackage = selfRow.packageName.ifBlank { Endpoints.APP_PACKAGE }
        val currentByPackage = current.associateBy { it.packageName }
        val desired = payload.dataList
            .filterNot { it.packageName == selfPackage || it.packageName == Endpoints.APP_PACKAGE }
            .associateBy { it.packageName }
        val keep = payload.keepPackages.toHashSet()
        val planned = HashSet<String>(desired.size + current.size)
        val entries = ArrayList<AppListPlanEntry>(desired.size + current.size)

        for (entry in desired.values) {
            val existing = currentByPackage[entry.packageName]
            if (existing == null) {
                entries += AppListPlanEntry(
                    packageName = entry.packageName,
                    change = AppListChange.INSERT,
                    name = entry.name,
                    current = null,
                    incoming = AppListVersion(entry.versionName, entry.versionCode),
                    fields = emptyList(),
                )
                planned += entry.packageName
                continue
            }
            val fields = changes(existing, entry, tekitPackages)
            if (fields.isEmpty()) {
                continue
            }
            entries += AppListPlanEntry(
                packageName = entry.packageName,
                change = AppListChange.UPDATE,
                name = entry.name,
                current = AppListVersion(existing.versionName, existing.versionCode),
                incoming = AppListVersion(entry.versionName, entry.versionCode),
                fields = fields,
            )
            planned += entry.packageName
        }

        for (row in current) {
            val packageName = row.packageName
            if (packageName.isBlank() ||
                packageName in desired ||
                packageName in keep ||
                packageName == selfPackage ||
                packageName == Endpoints.APP_PACKAGE ||
                !planned.add(packageName)
            ) {
                continue
            }
            entries += AppListPlanEntry(
                packageName = packageName,
                change = AppListChange.DELETE,
                name = row.name.ifBlank { packageName },
                current = AppListVersion(row.versionName, row.versionCode),
                incoming = null,
                fields = emptyList(),
            )
        }

        return AppListPlan(
            synced = payload.dataList.size,
            entries = entries.sortedBy { it.packageName },
        )
    }

    /** The columns an application-list update is allowed to report: the display name and version. */
    private fun changes(
        current: MdmRow,
        incoming: AppListEntry,
        tekitPackages: Set<String>,
    ): List<AppListFieldChange> = buildList {
        // tekit-owned rows keep their disguise name; only the installed version drives an update.
        if (incoming.packageName !in tekitPackages && current.name != incoming.name) {
            add(AppListFieldChange(AppListField.NAME, current.name, incoming.name))
        }
        if (current.versionCode != incoming.versionCode) {
            add(
                AppListFieldChange(
                    AppListField.VERSION_CODE,
                    current.versionCode.toString(),
                    incoming.versionCode.toString(),
                ),
            )
        }
    }
}

/** The catalogue row an `AppListEntry` writes: `iconUrl` is `APP_INFO.ICON` and `source` is `TYPE`. */
internal fun AppListEntry.toRow(): MdmRow = MdmRow(
    appId = appId,
    name = name,
    iconUrl = iconUrl,
    packageName = packageName,
    downloadUrl = downloadUrl,
    type = source,
    size = size,
    versionCode = versionCode,
    versionName = versionName,
    signature = signature,
    md5 = md5,
    rating = rating.toFloat(),
)
