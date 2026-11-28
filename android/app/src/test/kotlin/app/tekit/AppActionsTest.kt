package app.tekit

import org.junit.Assert.assertEquals
import org.junit.Test

class AppActionsTest {
    private fun available(versionCode: Int) = AvailableApp(
        appId = 1,
        name = "Example",
        packageName = "com.example",
        versionCode = versionCode,
        versionName = "1",
        size = 1,
        md5 = "md5",
        signature = "signature",
        rating = 0,
        downloadUrl = null,
        local = false,
    )

    private fun installed(versionCode: Long) = InstalledApp(
        versionCode = versionCode,
        versionName = "1",
        label = "Example",
        icon = null,
    )

    private fun item(managed: Boolean, installed: InstalledApp?, available: AvailableApp?) = AppItem(
        packageName = "com.example",
        name = "Example",
        installed = installed,
        available = available,
        managed = managed,
    )

    @Test
    fun `catalog offer installs when tekit has not installed it`() {
        val actions = AppListUiState().actionsFor(item(managed = false, installed = null, available = available(2)))
        assertEquals(listOf(AppAction.INSTALL), actions)
    }

    @Test
    fun `installed app with a higher available version offers update and uninstall`() {
        val actions = AppListUiState().actionsFor(
            item(managed = true, installed = installed(1), available = available(2)),
        )
        assertEquals(listOf(AppAction.UPDATE, AppAction.UNINSTALL), actions)
    }

    @Test
    fun `installed app never forces an update`() {
        val actions = AppListUiState().actionsFor(
            item(managed = true, installed = installed(2), available = available(2)),
        )
        assertEquals(listOf(AppAction.UNINSTALL), actions)
    }

    @Test
    fun `installed app without a source can only be uninstalled`() {
        val actions = AppListUiState().actionsFor(
            item(managed = true, installed = installed(2), available = null),
        )
        assertEquals(listOf(AppAction.UNINSTALL), actions)
    }

    @Test
    fun `managed package missing from PackageManager can be installed again`() {
        val actions = AppListUiState().actionsFor(
            item(managed = true, installed = null, available = available(2)),
        )
        assertEquals(listOf(AppAction.INSTALL), actions)
    }
}
