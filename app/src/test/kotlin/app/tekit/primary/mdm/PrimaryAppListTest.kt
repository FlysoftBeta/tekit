package app.tekit.primary.mdm

import app.tekit.ipc.DaemonClient
import app.tekit.primary.PrimaryState
import app.tekit.protocol.AppListEntry
import app.tekit.protocol.AppListPayload
import app.tekit.protocol.AppListPlan
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.WireJson
import app.tekit.state.AppState
import app.tekit.state.AppStateStore
import app.tekit.state.InstallClaim
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PrimaryAppListTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun aNewFetchInvalidatesAnEqualPlanHeldByAnotherReview() {
        val earlier = AppListPlan(1, emptyList())
        val latest = earlier.copy()
        val pending = PrimaryAppList.PendingPlan(latest, listOf(entry("app.one")), DaemonClient())
        assertTrue(pending.matches(latest))
        assertFalse(pending.matches(earlier))
        assertFalse(PrimaryAppList.PendingPlan(latest, emptyList(), pending.daemon).matches(latest))
    }

    @Test
    fun planningWithoutADaemonPublishesAndRethrowsTheRpcFailure() = runBlocking {
        val missingDaemon = RpcException(ErrorCode.UNAVAILABLE, "需要 daemon/暂不可用")
        val published = mutableListOf<Pair<String, String?>>()
        val appList = PrimaryAppList(
            record = record(this, AppStateStore(temp.root.resolve(AppStateStore.FILE_NAME))),
            readyDaemonClient = { throw missingDaemon },
            publish = { message, error -> published.add(message to error) },
        )

        assertSame(missingDaemon, runCatching { appList.plan() }.exceptionOrNull())
        val message = "读取应用列表失败：需要 daemon/暂不可用"
        assertEquals(listOf(message to message), published)
    }

    @Test
    fun updatingTheBlocklistPersistsAndPublishesTheNormalizedRecord() = runBlocking {
        val initial = AppState(
            appListBlocklist = listOf("com.example.old"),
            mdmScope = listOf("com.example.keep"),
        )
        val store = AppStateStore(temp.root.resolve(AppStateStore.FILE_NAME))
        store.loadOrSeed(initial)
        val record = record(this, store)
        record.start {}
        check(record.awaitLoad() == null)
        val appList = PrimaryAppList(
            record = record,
            readyDaemonClient = { error("blocklist settings are local") },
            publish = { _, _ -> error("saving the blocklist does not publish an app-list message") },
        )

        appList.updateBlocklist(setOf(" com.example.z ", " ", "com.example.a", "com.example.z"))

        val expected = initial.copy(appListBlocklist = listOf("com.example.a", "com.example.z"))
        assertEquals(expected, store.loadOrSeed(AppState()).state)
        assertEquals(expected, record.state)
    }

    @Test
    fun thePayloadKeepsManagedScopedAndPendingPackages() {
        val state = AppState(
            managedApps = listOf("com.example.one", "com.example.shared"),
            mdmScope = listOf(
                "com.example.one",
                " com.example.old ",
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
    fun thePayloadDoesNotChangeTheStateAndIgnoresTheBlocklist() {
        val state = AppState(
            managedApps = listOf("com.example.one"),
            mdmScope = listOf("com.example.one"),
            installClaims = emptyList(),
            appListBlocklist = listOf("com.example.blocked"),
        )

        val payload = appListPayload(state, emptyList())

        assertEquals(emptyList<AppListEntry>(), payload.dataList)
        assertEquals(listOf("com.example.one"), payload.keepPackages)
        assertEquals(listOf("com.example.blocked"), state.appListBlocklist)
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

    private fun record(scope: CoroutineScope, store: AppStateStore): PrimaryState {
        var published = AppState()
        return PrimaryState(
            store = store,
            scope = scope,
            readPublished = { published },
            publish = { next, _ -> published = next },
            reportError = { error(it) },
        )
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
