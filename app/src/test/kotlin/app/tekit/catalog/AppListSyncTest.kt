package app.tekit.catalog

import app.tekit.protocol.AppListEntry
import app.tekit.protocol.AppListPayload
import app.tekit.protocol.WireJson
import app.tekit.state.AppState
import app.tekit.state.InstallClaim
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class AppListSyncTest {
    @Test
    fun thePayloadKeepsManagedScopedAndPendingPackages() {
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

        assertEquals(
            AppListPayload(
                dataList = entries,
                keepPackages = listOf(
                    "com.example.one",
                    "com.example.shared",
                    "com.example.old",
                    "com.example.pending",
                ),
            ),
            payload,
        )
    }

    @Test
    fun thePayloadExcludesBlockedPackagesFromBothIncomingChangesAndDeletions() {
        val blocked = entry("com.example.blocked")
        val available = entry("com.example.available")
        val state = AppState(
            managedApps = listOf("com.example.one"),
            blockedSystemApps = listOf(blocked.packageName),
        )

        val payload = appListPayload(state, listOf(blocked, available))

        assertEquals(listOf(available), payload.dataList)
        assertEquals(listOf("com.example.one", blocked.packageName), payload.keepPackages)
    }

    @Test
    fun aFreshPayloadIncludesAnUnblockedPackageAgain() {
        val entry = entry("com.example.unblocked")
        val state = AppState(blockedSystemApps = listOf(entry.packageName))

        val payload = appListPayload(state.copy(blockedSystemApps = emptyList()), listOf(entry))

        assertEquals(listOf(entry), payload.dataList)
        assertEquals(emptyList<String>(), payload.keepPackages)
    }

    @Test
    fun thePayloadDoesNotCarryAScope() {
        val payload = appListPayload(
            AppState(managedApps = listOf("com.example.one"), mdmScope = listOf("com.example.two")),
            emptyList(),
        )

        val text = WireJson.json.encodeToString(AppListPayload.serializer(), payload)

        assertFalse(text.contains("scope"))
        assertEquals(listOf("com.example.one", "com.example.two"), payload.keepPackages)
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
