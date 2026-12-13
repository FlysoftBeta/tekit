package app.tekit

import app.tekit.protocol.AppListEntry
import app.tekit.state.AppState
import app.tekit.state.InstallClaim
import org.junit.Assert.assertEquals
import org.junit.Test

class AppListSyncTest {
    @Test
    fun thePayloadKeepsManagedAndPendingPackagesAndScopesOnlyTheMdmRows() {
        val state = AppState(
            managedApps = listOf("com.example.one", "com.example.shared"),
            mdmScope = listOf(
                "com.example.one",
                "com.example.old",
                "com.example.old",
                " ",
            ),
            installClaims = listOf(
                InstallClaim(packageName = "com.example.shared", versionCode = 2, claimedAt = 0L),
                InstallClaim(packageName = "com.example.pending", versionCode = 3, claimedAt = 0L),
            ),
        )
        val entries = listOf(entry("com.example.new"))

        val payload = appListPayload(state, entries)

        assertEquals(entries, payload.dataList)
        assertEquals(
            listOf("com.example.one", "com.example.shared", "com.example.pending"),
            payload.keepPackages,
        )
        assertEquals(listOf("com.example.one", "com.example.old"), payload.scope)
    }

    @Test
    fun thePayloadDoesNotChangeTheState() {
        val state = AppState(
            managedApps = listOf("com.example.one"),
            mdmScope = listOf("com.example.one"),
            installClaims = emptyList(),
            appListBlocklist = listOf("com.example.blocked"),
        )

        val payload = appListPayload(state, emptyList())

        assertEquals(emptyList<AppListEntry>(), payload.dataList)
        assertEquals(listOf("com.example.one"), payload.keepPackages)
        assertEquals(listOf("com.example.one"), payload.scope)
        assertEquals(listOf("com.example.blocked"), state.appListBlocklist)
    }

    private fun entry(packageName: String): AppListEntry = AppListEntry(
        appId = 1L,
        name = packageName,
        iconUrl = "",
        packageName = packageName,
        downloadUrl = "",
        signature = "abcdef0123456789abcdef0123456789",
        md5 = "0123456789abcdef0123456789abcdef",
        size = 0L,
        versionCode = 1,
        versionName = "1.0",
        rating = 0.0,
        source = 0,
    )
}
