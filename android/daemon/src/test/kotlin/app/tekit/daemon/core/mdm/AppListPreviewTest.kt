package app.tekit.daemon.core.mdm

import app.tekit.protocol.AppListChange
import app.tekit.protocol.AppListChangeKey
import app.tekit.protocol.AppListDatabase
import app.tekit.protocol.AppListField
import app.tekit.protocol.AppListFieldChange
import app.tekit.protocol.AppListVersion
import app.tekit.protocol.MdmAppRow
import org.junit.Assert.assertEquals
import org.junit.Test

class AppListPreviewTest {
    private fun row(packageName: String, versionCode: Int = 1) = MdmAppRow(
        packageName = packageName,
        name = "name-$packageName",
        versionCode = versionCode,
        versionName = "v$versionCode",
    )

    @Test
    fun `entries merge both databases and are ordered insert, update, delete`() {
        val store = listOf(row("gone"), row("changed", versionCode = 1))
        val service = listOf(row("changed", versionCode = 1))
        val desired = listOf(row("new"), row("changed", versionCode = 2))
        val entries = AppListPreview.entries(
            listOf(
                DatabasePlan(AppListDatabase.STORE, store, SyncPlan.compute(store, desired)),
                DatabasePlan(AppListDatabase.SERVICE, service, SyncPlan.compute(service, desired)),
            ),
        )
        assertEquals(
            listOf(
                AppListChangeKey("new", AppListChange.INSERT),
                AppListChangeKey("changed", AppListChange.UPDATE),
                AppListChangeKey("gone", AppListChange.DELETE),
            ),
            entries.map { AppListChangeKey(it.packageName, it.change) },
        )
        val update = entries[1]
        assertEquals(AppListVersion("v1", 1), update.current)
        assertEquals(AppListVersion("v2", 2), update.incoming)
        assertEquals(listOf(AppListDatabase.STORE, AppListDatabase.SERVICE), update.databases)
        assertEquals(listOf(AppListDatabase.STORE), entries[2].databases)
        assertEquals("name-gone", entries[2].name)
    }

    @Test
    fun `only keeps the selected changes and the ensured row`() {
        val self = row("app.tekit")
        val plan = SyncPlan.compute(
            current = listOf(row("gone"), row("old", versionCode = 1)),
            desired = listOf(row("new"), row("old", versionCode = 2)),
            ensureRow = self,
        )
        val selected = plan.only(
            setOf(AppListChangeKey("new", AppListChange.INSERT), AppListChangeKey("gone", AppListChange.UPDATE)),
        )
        assertEquals(listOf("new"), selected.insertRows.map { it.packageName })
        assertEquals(emptyList<MdmAppRow>(), selected.updateRows)
        assertEquals(emptyList<String>(), selected.deletePackages)
        assertEquals(self, selected.ensureRow)
    }

    @Test
    fun `an update lists its name and versionCode changes`() {
        val current = listOf(row("same").copy(name = "old", versionCode = 1))
        val desired = listOf(row("same").copy(name = "new", versionCode = 2))
        val entries = AppListPreview.entries(
            listOf(DatabasePlan(AppListDatabase.STORE, current, SyncPlan.compute(current, desired))),
        )
        assertEquals(
            listOf(
                AppListFieldChange(AppListField.NAME, "old", "new"),
                AppListFieldChange(AppListField.VERSION_CODE, "1", "2"),
            ),
            entries.single().fields,
        )
    }
}
