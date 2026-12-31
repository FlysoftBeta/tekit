package app.tekit.daemon.dehydrate

import app.tekit.protocol.MdmRow
import org.junit.Assert.assertEquals
import org.junit.Test

class DehydrateCatalogueTest {
    @Test
    fun onlyRowsOfHiddenPackagesAreDeleted() {
        val rows =
            listOf(
                row("com.example.hidden"),
                row("com.example.already-hidden"),
                row("com.example.visible-system-app"),
                row(""),
            )

        val selected =
            catalogueRowsToDelete(
                rows,
                hidden = setOf("com.example.hidden", "com.example.already-hidden"),
            )

        assertEquals(
            listOf("com.example.hidden", "com.example.already-hidden"),
            selected.map { it.packageName },
        )
    }

    @Test
    fun aPackageWhoseHideFailedKeepsItsRow() {
        val rows = listOf(row("com.example.managed"), row("app.tekit"))

        val selected = catalogueRowsToDelete(rows, hidden = emptySet())

        assertEquals(emptyList<MdmRow>(), selected)
    }

    @Test
    fun tekitSelfRowIsDeletedWithTheOtherHiddenRows() {
        val rows = listOf(row("app.tekit"), row("com.example.hidden"))

        val selected = catalogueRowsToDelete(rows, hidden = setOf("app.tekit", "com.example.hidden"))

        assertEquals(listOf("app.tekit", "com.example.hidden"), selected.map { it.packageName })
    }

    private fun row(packageName: String): MdmRow =
        MdmRow(
            appId = 0L,
            name = packageName,
            iconUrl = null,
            packageName = packageName,
            downloadUrl = "",
            type = 0,
            size = 0L,
            versionCode = 1,
            versionName = "1",
            signature = "aa",
            md5 = "bb",
            rating = 0f,
        )
}
