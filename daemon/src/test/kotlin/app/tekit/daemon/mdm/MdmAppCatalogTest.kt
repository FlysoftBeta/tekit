package app.tekit.daemon.mdm

import app.tekit.protocol.Endpoints
import app.tekit.protocol.InstalledPackageVersion
import app.tekit.protocol.MdmRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MdmAppCatalogTest {
    @Test
    fun keepsTheHighestVersionOfADuplicatedPackage() {
        val apps = MdmAppCatalog.apps(
            listOf(
                row("com.example.one", versionCode = 1),
                row("com.example.two", versionCode = 1),
                row("com.example.one", versionCode = 5),
            ),
        ) { null }.apps

        assertEquals(listOf("com.example.one", "com.example.two"), apps.map { it.row.packageName })
        assertEquals(5, apps.first().row.versionCode)
    }

    @Test
    fun skipsBlankPackageNamesAndTekitItself() {
        val apps = MdmAppCatalog.apps(
            listOf(row(""), row(" "), row(Endpoints.APP_PACKAGE), row("com.example.one")),
        ) { null }.apps

        assertEquals(listOf("com.example.one"), apps.map { it.row.packageName })
    }

    @Test
    fun capsTheListAndReportsTruncation() {
        val rows = (0..MdmAppCatalog.MAX_APPS).map { row("com.example.$it") }
        val queried = mutableListOf<String>()

        val apps = MdmAppCatalog.apps(rows) { packageName ->
            queried += packageName
            null
        }

        assertTrue(apps.truncated)
        assertEquals(MdmAppCatalog.MAX_APPS, apps.apps.size)
        assertEquals(MdmAppCatalog.MAX_APPS, queried.size)
        assertEquals("com.example.0", apps.apps.first().row.packageName)
        assertEquals(
            "com.example.${MdmAppCatalog.MAX_APPS - 1}",
            apps.apps.last().row.packageName,
        )
    }

    @Test
    fun reportsNoTruncationExactlyAtTheCap() {
        val rows = (0 until MdmAppCatalog.MAX_APPS).map { row("com.example.$it") }

        val apps = MdmAppCatalog.apps(rows) { null }

        assertFalse(apps.truncated)
        assertEquals(MdmAppCatalog.MAX_APPS, apps.apps.size)
    }

    @Test
    fun pairsTheInstalledVersion() {
        val installed = InstalledPackageVersion(versionCode = 4_294_967_410L, versionName = "7.0")

        val app = MdmAppCatalog.apps(listOf(row("com.example.one", 114))) { installed }.apps.single()

        assertEquals(114, app.row.versionCode)
        assertEquals(4_294_967_410L, app.installedVersionCode)
        assertEquals("7.0", app.installedVersionName)
    }

    @Test
    fun leavesTheInstalledVersionNullWhenThePackageIsAbsent() {
        val app = MdmAppCatalog.apps(listOf(row("com.example.one"))) { null }.apps.single()

        assertNull(app.installedVersionCode)
        assertNull(app.installedVersionName)
    }

    private fun row(
        packageName: String,
        versionCode: Int = 1,
    ): MdmRow = MdmRow(
        appId = 1L,
        name = packageName,
        packageName = packageName,
        downloadUrl = "https://example.test/$packageName.apk",
        type = 0,
        size = 1_024L,
        versionCode = versionCode,
        versionName = versionCode.toString(),
        signature = "fedcba9876543210fedcba9876543210",
        md5 = "0123456789abcdef0123456789abcdef",
        rating = 4.5f,
    )
}
