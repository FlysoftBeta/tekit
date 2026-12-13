package app.tekit.daemon.mdm

import app.tekit.protocol.Endpoints
import app.tekit.protocol.MdmRow
import org.junit.Assert.assertEquals
import org.junit.Test

class ReconcilePlanTest {
    @Test
    fun deletesOnlyScopedPackagesThatAreNoLongerManaged() {
        val rows = listOf(
            row(Endpoints.APP_PACKAGE),
            row("com.example.managed"),
            row("com.example.old"),
            row("com.oem.app"),
        )

        val plan = ReconcilePlan.compute(
            rows,
            scope = listOf("com.example.managed", "com.example.old"),
            managed = listOf("com.example.managed"),
        )

        assertEquals(listOf("com.example.old"), plan.deletePackages)
        assertEquals(emptyList<String>(), plan.missing)
    }

    @Test
    fun neverDeletesTheSelfRow() {
        val plan = ReconcilePlan.compute(
            listOf(row(Endpoints.APP_PACKAGE)),
            scope = listOf(Endpoints.APP_PACKAGE),
            managed = emptyList(),
        )

        assertEquals(emptyList<String>(), plan.deletePackages)
    }

    @Test
    fun leavesRowsOutsideTheScopeAlone() {
        val rows = listOf(row("com.oem.one"), row("com.example.old"))

        val plan = ReconcilePlan.compute(rows, scope = listOf("com.example.old"), managed = emptyList())

        assertEquals(listOf("com.example.old"), plan.deletePackages)
    }

    @Test
    fun reportsManagedPackagesWithoutARowInOrder() {
        val plan = ReconcilePlan.compute(
            listOf(row("com.example.present")),
            scope = emptyList(),
            managed = listOf("com.example.z", "com.example.present", "com.example.a"),
        )

        assertEquals(listOf("com.example.a", "com.example.z"), plan.missing)
    }

    @Test
    fun ignoresBlankAndDuplicateScopeEntries() {
        val plan = ReconcilePlan.compute(
            listOf(row("com.example.old")),
            scope = listOf(" ", "com.example.old", "com.example.old"),
            managed = emptyList(),
        )

        assertEquals(listOf("com.example.old"), plan.deletePackages)
    }

    private fun row(packageName: String, name: String = packageName): MdmRow = MdmRow(
        appId = 1L,
        name = name,
        packageName = packageName,
        downloadUrl = "https://example.com/$packageName.apk",
        type = 0,
        size = 0L,
        versionCode = 1,
        versionName = "1",
        signature = "signature",
        md5 = "md5",
        rating = 0f,
    )
}
