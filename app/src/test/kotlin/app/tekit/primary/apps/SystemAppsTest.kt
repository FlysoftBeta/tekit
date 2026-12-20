package app.tekit.primary.apps

import app.tekit.protocol.MdmApp
import app.tekit.protocol.MdmApps
import app.tekit.protocol.MdmRow
import app.tekit.state.AppState
import app.tekit.state.InstallClaim
import org.junit.Assert.assertEquals
import org.junit.Test

class SystemAppsTest {
    @Test
    fun theListExcludesTekitAndPackagesFromOutsideAppManagement() {
        val catalogue = MdmApps(
            apps = listOf(
                app("app.tekit"),
                app("com.example.managed"),
                app("com.example.scoped"),
                app("com.example.pending"),
                app("com.example.free"),
            ),
        )
        val state = AppState(
            managedApps = listOf("com.example.managed"),
            mdmScope = listOf(" com.example.scoped "),
            installClaims = listOf(InstallClaim("com.example.pending", 7, 1L)),
        )

        val listed = systemAppsOf(catalogue, state)

        assertEquals(listOf("com.example.free"), listed.map { it.row.packageName })
    }

    @Test
    fun theInstalledFactsSelectTheStatus() {
        val catalogue = MdmApps(
            apps = listOf(
                app("com.example.missing"),
                app("com.example.same", installedVersionCode = 7, installedVersionName = "1.7"),
                app("com.example.old", installedVersionCode = 6),
                app("com.example.ahead", installedVersionCode = 0x1_0000_0007L),
                app("com.example.invalid", versionCode = 0),
            ),
        )

        val byPackage = systemAppsOf(catalogue, AppState()).associateBy { it.row.packageName }

        assertEquals(SystemAppStatus.NOT_INSTALLED, byPackage.getValue("com.example.missing").status)
        assertEquals(SystemAppStatus.INSTALLED, byPackage.getValue("com.example.same").status)
        assertEquals(SystemAppStatus.UPDATE_AVAILABLE, byPackage.getValue("com.example.old").status)
        assertEquals(SystemAppStatus.VERSION_AHEAD, byPackage.getValue("com.example.ahead").status)
        assertEquals(SystemAppStatus.INVALID, byPackage.getValue("com.example.invalid").status)
        assertEquals(7L, byPackage.getValue("com.example.same").installedVersionCode)
        assertEquals("1.7", byPackage.getValue("com.example.same").installedVersionName)
        assertEquals(0x1_0000_0007L, byPackage.getValue("com.example.ahead").installedVersionCode)
    }

    @Test
    fun rowsWithoutAPackageNameAreSkipped() {
        val catalogue = MdmApps(apps = listOf(app(""), app("com.example.free")))

        val listed = systemAppsOf(catalogue, AppState())

        assertEquals(listOf("com.example.free"), listed.map { it.row.packageName })
    }

    private fun app(
        packageName: String,
        versionCode: Int = 7,
        installedVersionCode: Long? = null,
        installedVersionName: String? = null,
    ): MdmApp =
        MdmApp(
            row = MdmRow(
                appId = 1L,
                name = "Example",
                iconUrl = null,
                packageName = packageName,
                downloadUrl = "https://cdn.example/$packageName.apk",
                type = 1,
                size = 1_024L,
                versionCode = versionCode,
                versionName = "1.$versionCode",
                signature = "fedcba9876543210fedcba9876543210",
                md5 = "0123456789abcdef0123456789abcdef",
                rating = 4.5f,
            ),
            installedVersionCode = installedVersionCode,
            installedVersionName = installedVersionName,
        )
}
