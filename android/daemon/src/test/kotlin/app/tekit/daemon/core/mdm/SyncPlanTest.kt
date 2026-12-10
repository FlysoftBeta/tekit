package app.tekit.daemon.core.mdm

import app.tekit.protocol.MdmAppRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncPlanTest {
    private fun row(
        packageName: String,
        versionCode: Int = 1,
        name: String = packageName,
        showHiding: Int = 0,
    ): MdmAppRow = MdmAppRow(
        packageName = packageName,
        name = name,
        versionCode = versionCode,
        showHiding = showHiding,
    )

    @Test
    fun `new packages are inserted, changed packages updated and missing ones deleted`() {
        val current = listOf(row("a", versionCode = 1), row("b", versionCode = 1), row("gone"))
        val desired = listOf(row("a", versionCode = 2), row("b", versionCode = 1), row("new"))
        val plan = SyncPlan.compute(current, desired)
        assertEquals(listOf("gone"), plan.deletePackages)
        assertEquals(listOf("a"), plan.updateRows.map { it.packageName })
        assertEquals(listOf("new"), plan.insertRows.map { it.packageName })
    }

    @Test
    fun `unchanged values are not rewritten`() {
        val current = listOf(row("a", versionCode = 2), row("b"))
        val plan = SyncPlan.compute(current, current)
        assertTrue(plan.deletePackages.isEmpty())
        assertTrue(plan.updateRows.isEmpty())
        assertTrue(plan.insertRows.isEmpty())
    }

    @Test
    fun `the ensured row is never deleted and is reasserted`() {
        val self = row("app.tekit", versionCode = 16, showHiding = 1)
        val current = listOf(row("app.tekit", versionCode = 15), row("a"))
        val plan = SyncPlan.compute(current, listOf(row("a")), self)
        assertTrue(plan.deletePackages.isEmpty())
        assertEquals(self, plan.ensureRow)
        assertTrue(plan.updateRows.isEmpty())
    }

    @Test
    fun `deleting an ensured package is impossible even when it is not desired`() {
        val self = row("app.tekit")
        val current = listOf(self)
        val plan = SyncPlan.compute(current, emptyList(), self)
        assertTrue(plan.deletePackages.isEmpty())
    }

    @Test
    fun `columns other than name and versionCode do not make an update`() {
        val current = listOf(row("a").copy(appId = 1, iconUrl = "old", downloadUrl = "old"))
        val desired = listOf(row("a").copy(appId = 2, iconUrl = "new", downloadUrl = "new"))
        assertTrue(SyncPlan.compute(current, desired).updateRows.isEmpty())
    }

    @Test
    fun `a single upsert compares every column`() {
        val current = listOf(row("a").copy(downloadUrl = "old"))
        val plan = SyncPlan.upsert(current, row("a").copy(downloadUrl = "new"))
        assertEquals(listOf("a"), plan.updateRows.map { it.packageName })
    }

    @Test
    fun `kept packages are not deleted but are still updated`() {
        val current = listOf(row("managed", versionCode = 1), row("listed", versionCode = 1), row("gone"))
        val desired = listOf(row("managed", versionCode = 2))
        val plan = SyncPlan.compute(current, desired, keepPackages = setOf("managed", "listed"))
        assertEquals(listOf("gone"), plan.deletePackages)
        assertEquals(listOf("managed"), plan.updateRows.map { it.packageName })
    }

    @Test
    fun `upsert of a single row plans update or insert`() {
        val current = listOf(row("a"))
        assertEquals(listOf("a"), SyncPlan.upsert(current, row("a", versionCode = 2)).updateRows.map { it.packageName })
        assertEquals(listOf("b"), SyncPlan.upsert(current, row("b")).insertRows.map { it.packageName })
        assertTrue(SyncPlan.upsert(current, row("a")).insertRows.isEmpty())
        assertTrue(SyncPlan.upsert(current, row("a")).updateRows.isEmpty())
    }

    @Test
    fun `only keeps the ensure row and the hide lists while filtering the selected changes`() {
        val plan = SyncPlan(
            deletePackages = listOf("drop"),
            insertRows = listOf(row("add")),
            ensureRow = row("app.tekit"),
            hidePackages = listOf("app.tekit"),
            unhidePackages = listOf("drop"),
        )
        val filtered = plan.only(emptySet())
        assertTrue(filtered.deletePackages.isEmpty())
        assertTrue(filtered.insertRows.isEmpty())
        assertEquals(row("app.tekit"), filtered.ensureRow)
        assertEquals(listOf("app.tekit"), filtered.hidePackages)
        assertEquals(listOf("drop"), filtered.unhidePackages)
    }

    @Test
    fun `reconcile deletes scope rows no longer managed and reasserts self`() {
        val self = row("app.tekit", versionCode = 16, showHiding = 1)
        val current = listOf(row("app.tekit", versionCode = 15), row("kept"), row("aborted"), row("oem"))
        val plan = SyncPlan.reconcile(
            current,
            scope = setOf("kept", "aborted"),
            keep = setOf("kept"),
            ensureRow = self,
        )
        assertEquals(listOf("aborted"), plan.deletePackages)
        assertEquals(self, plan.ensureRow)
        assertTrue(plan.updateRows.isEmpty())
        assertTrue(plan.insertRows.isEmpty())
    }

    @Test
    fun `reconcile never touches rows outside the scope`() {
        val self = row("app.tekit")
        val current = listOf(row("oem1"), row("oem2"), row("aborted"))
        val plan = SyncPlan.reconcile(current, scope = setOf("aborted"), keep = emptySet(), ensureRow = self)
        assertEquals(listOf("aborted"), plan.deletePackages)
    }

    @Test
    fun `reconcile never deletes self even when it is in scope but not managed`() {
        val self = row("app.tekit")
        val current = listOf(self, row("managed"))
        val plan = SyncPlan.reconcile(
            current,
            scope = setOf("app.tekit", "managed"),
            keep = setOf("managed"),
            ensureRow = self,
        )
        assertTrue(plan.deletePackages.isEmpty())
        assertEquals(self, plan.ensureRow)
    }
}
