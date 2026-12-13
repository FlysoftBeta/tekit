package app.tekit.daemon.mdm

import app.tekit.protocol.AppListChange
import app.tekit.protocol.AppListEntry
import app.tekit.protocol.AppListField
import app.tekit.protocol.AppListFieldChange
import app.tekit.protocol.AppListPayload
import app.tekit.protocol.AppListPlanEntry
import app.tekit.protocol.AppListVersion
import app.tekit.protocol.Endpoints
import app.tekit.protocol.MdmRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppListPlanTest {
    @Test
    fun insertsPackagesTheCatalogueDoesNotHave() {
        val plan = AppListPlanner.compute(
            current = emptyList(),
            payload = payload(entry("com.example.two"), entry("com.example.one")),
            selfRow = selfRow(),
        )

        assertEquals(2, plan.synced)
        assertEquals(
            listOf("com.example.one", "com.example.two"),
            plan.entries.map { it.packageName },
        )
        assertEquals(AppListChange.INSERT, plan.entries.first().change)
        assertEquals(AppListVersion("1.0", 1), plan.entries.first().incoming)
        assertNull(plan.entries.first().current)
        assertTrue(plan.entries.all { it.fields.isEmpty() })
    }

    @Test
    fun updatesOnlyNameAndVersionCode() {
        val current = row("com.example.one", name = "Old", versionCode = 1, versionName = "1.0")
        val incoming = entry("com.example.one", name = "New", versionCode = 2, versionName = "2.0")

        val plan = AppListPlanner.compute(listOf(current), payload(incoming), selfRow())

        val entry = plan.entries.single()
        assertEquals(AppListChange.UPDATE, entry.change)
        assertEquals("New", entry.name)
        assertEquals(AppListVersion("1.0", 1), entry.current)
        assertEquals(AppListVersion("2.0", 2), entry.incoming)
        assertEquals(
            listOf(
                AppListFieldChange(AppListField.NAME, "Old", "New"),
                AppListFieldChange(AppListField.VERSION_CODE, "1", "2"),
            ),
            entry.fields,
        )
    }

    @Test
    fun leavesUnchangedPackagesOutOfThePlan() {
        val current = row("com.example.one", name = "One", versionCode = 1, versionName = "1.0")
        val incoming = entry(
            "com.example.one",
            name = "One",
            versionCode = 1,
            versionName = "1.0",
        ).copy(
            iconUrl = "https://example.test/other-icon.png",
            downloadUrl = "https://example.test/other.apk",
            source = 9,
            size = 99L,
            rating = 1.0,
        )

        val plan = AppListPlanner.compute(listOf(current), payload(incoming), selfRow())

        assertTrue(plan.entries.isEmpty())
    }

    @Test
    fun deletesOnlyScopedRowsThatAreNeitherDesiredNorKept() {
        val current = listOf(
            row("com.example.old", name = "Old"),
            row("com.example.kept"),
            row("com.oem.app"),
            row(Endpoints.APP_PACKAGE),
        )
        val payload = AppListPayload(
            dataList = emptyList(),
            keepPackages = listOf("com.example.kept"),
            scope = listOf("com.example.old", "com.example.kept", Endpoints.APP_PACKAGE),
        )

        val plan = AppListPlanner.compute(current, payload, selfRow())

        assertEquals(listOf("com.example.old"), plan.entries.deletePackages())
        assertEquals("Old", plan.entries.single().name)
        assertNull(plan.entries.single().incoming)
    }

    @Test
    fun neverDeletesSelfEvenWhenScopedAndDesiredIsEmpty() {
        val payload = AppListPayload(
            dataList = emptyList(),
            keepPackages = emptyList(),
            scope = listOf(Endpoints.APP_PACKAGE),
        )

        val plan = AppListPlanner.compute(
            listOf(row(Endpoints.APP_PACKAGE, name = "tekit")),
            payload,
            selfRow(),
        )

        assertTrue(plan.entries.isEmpty())
    }

    @Test
    fun keepsSelfOutOfTheEntries() {
        val current = listOf(row(Endpoints.APP_PACKAGE, name = "tekit", versionCode = 1))
        val payload = payload(
            entry(Endpoints.APP_PACKAGE, name = "Spoofed", versionCode = 2),
            entry("com.example.one"),
        )

        val plan = AppListPlanner.compute(current, payload, selfRow())

        assertEquals(2, plan.synced)
        assertEquals(listOf("com.example.one"), plan.entries.map { it.packageName })
        assertEquals(AppListChange.INSERT, plan.entries.single().change)
    }

    @Test
    fun ordersEntriesByPackageName() {
        val current = listOf(row("com.example.z"))
        val payload = AppListPayload(
            dataList = listOf(entry("com.example.b"), entry("com.example.a")),
            keepPackages = emptyList(),
            scope = listOf("com.example.z"),
        )

        val plan = AppListPlanner.compute(current, payload, selfRow())

        assertEquals(
            listOf("com.example.a", "com.example.b", "com.example.z"),
            plan.entries.map { it.packageName },
        )
        assertEquals(
            listOf(AppListChange.INSERT, AppListChange.INSERT, AppListChange.DELETE),
            plan.entries.map { it.change },
        )
    }

    @Test
    fun mapsAnEntryToItsCatalogueRow() {
        val row = entry("com.example.one", name = "One", versionCode = 3, versionName = "3.0").toRow()

        assertEquals("com.example.one", row.packageName)
        assertEquals("One", row.name)
        assertEquals("https://example.test/icon.png", row.iconUrl)
        assertEquals(2, row.type)
        assertEquals(3, row.versionCode)
        assertEquals("3.0", row.versionName)
        assertEquals(4.5f, row.rating, 0.0f)
    }

    private fun List<AppListPlanEntry>.deletePackages(): List<String> =
        filter { it.change == AppListChange.DELETE }.map { it.packageName }

    private fun selfRow(): MdmRow = row(Endpoints.APP_PACKAGE, name = "tekit")

    private fun payload(vararg entries: AppListEntry): AppListPayload = AppListPayload(
        dataList = entries.toList(),
        keepPackages = emptyList(),
        scope = emptyList(),
    )

    private fun entry(
        packageName: String,
        name: String = "Example",
        versionCode: Int = 1,
        versionName: String = "1.0",
    ): AppListEntry = AppListEntry(
        appId = 42L,
        name = name,
        iconUrl = "https://example.test/icon.png",
        packageName = packageName,
        downloadUrl = "https://example.test/$packageName.apk",
        signature = "fedcba9876543210fedcba9876543210",
        md5 = "0123456789abcdef0123456789abcdef",
        size = 1_024L,
        versionCode = versionCode,
        versionName = versionName,
        rating = 4.5,
        source = 2,
    )

    private fun row(
        packageName: String,
        name: String = "Example",
        versionCode: Int = 1,
        versionName: String = "1.0",
    ): MdmRow = MdmRow(
        appId = 42L,
        name = name,
        iconUrl = null,
        packageName = packageName,
        downloadUrl = "https://example.test/$packageName.apk",
        type = 0,
        size = 1_024L,
        versionCode = versionCode,
        versionName = versionName,
        signature = "fedcba9876543210fedcba9876543210",
        md5 = "0123456789abcdef0123456789abcdef",
        rating = 4.5f,
    )
}
