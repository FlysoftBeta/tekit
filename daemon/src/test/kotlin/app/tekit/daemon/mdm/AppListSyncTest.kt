package app.tekit.daemon.mdm

import app.tekit.protocol.AppListApply
import app.tekit.protocol.AppListChange.DELETE
import app.tekit.protocol.AppListChange.INSERT
import app.tekit.protocol.AppListChange.UPDATE
import app.tekit.protocol.AppListChangeKey
import app.tekit.protocol.AppListEntry
import app.tekit.protocol.AppListPayload
import app.tekit.protocol.AppListSyncResult
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmRow
import app.tekit.protocol.RpcException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AppListSyncTest {
    @Test
    fun plansWithoutWritesAndAppliesOnlySelectedChangesThatStillMatch() = runBlocking {
        val kept = entry("com.example.keep").toRow()
        val self = entry(Endpoints.APP_PACKAGE).toRow()
        val deleted = entry("com.example.delete").toRow()
        val current = entry("com.example.update").toRow()
        val updated = entry(current.packageName, version = 2)
        val inserted = entry("com.example.insert")
        val stale = entry("com.example.stale")
        val unselected = entry("com.example.unselected")
        val catalog = MemoryCatalog(kept, self, deleted, deleted, current)
        val sync = catalog.sync(mainCompanionInstalled = false)
        val payload = AppListPayload(
            dataList = listOf(updated, inserted, stale, unselected, entry(self.packageName, version = 99)),
            keepPackages = listOf(kept.packageName),
        )

        val plan = sync.plan { payload }
        assertEquals(
            listOf(
                AppListChangeKey(deleted.packageName, DELETE),
                AppListChangeKey(inserted.packageName, INSERT),
                AppListChangeKey(stale.packageName, INSERT),
                AppListChangeKey(unselected.packageName, INSERT),
                AppListChangeKey(updated.packageName, UPDATE),
            ),
            plan.entries.map { AppListChangeKey(it.packageName, it.change) },
        )
        assertEquals(listOf("query"), catalog.calls)
        assertEquals(listOf(kept, self, deleted, deleted, current), catalog.rows)

        val otherWriter = stale.copy(versionCode = 3).toRow()
        catalog.rows += otherWriter
        val readback = entry("com.example.readback").toRow()
        catalog.afterRefresh = { catalog.rows += readback }
        catalog.calls.clear()

        val applied = sync.apply(
            AppListApply(
                listOf(
                    AppListChangeKey(deleted.packageName, DELETE),
                    AppListChangeKey(inserted.packageName, INSERT),
                    AppListChangeKey(stale.packageName, INSERT),
                    AppListChangeKey(updated.packageName, UPDATE),
                    AppListChangeKey(kept.packageName, DELETE),
                    AppListChangeKey(self.packageName, UPDATE),
                ),
            ),
        ) { payload }

        assertEquals(AppListSyncResult(synced = 5, inserted = 1, updated = 1, deleted = 2, rows = 6), applied)
        assertEquals(
            listOf(
                "query", "delete:${deleted.packageName}", "upsert:${inserted.packageName}",
                "upsert:${updated.packageName}", "refresh", "query",
            ),
            catalog.calls,
        )
        assertEquals(
            setOf(kept, self, inserted.toRow(), otherWriter, updated.toRow(), readback),
            catalog.rows.toSet(),
        )
    }

    @Test
    fun writesTheInstalledCompanionRowFromAttachedMetadataAfterSelectedChanges() = runBlocking {
        val removable = entry("com.example.remove").toRow()
        val catalog = MemoryCatalog(removable)
        val sync = catalog.sync(mainCompanionInstalled = true)
        val installed = entry("com.example.identity").copy(name = "Identity", source = 7)
        val payload = AppListPayload(listOf(installed, entry(Endpoints.APP_PACKAGE, version = 99)), emptyList())

        val result = sync.apply(
            AppListApply(
                listOf(
                    AppListChangeKey(installed.packageName, INSERT),
                    AppListChangeKey(removable.packageName, DELETE),
                    AppListChangeKey(Endpoints.APP_PACKAGE, INSERT),
                ),
            ),
        ) { payload }

        assertEquals(AppListSyncResult(synced = 2, inserted = 1, updated = 0, deleted = 1, rows = 2), result)
        assertEquals(
            listOf(installed.toRow(), SelfRegistration.row(METADATA, "Identity" to 7)),
            catalog.rows,
        )
        assertEquals(
            listOf(
                "query", "upsert:${installed.packageName}", "delete:${removable.packageName}",
                "query", "upsert:${Endpoints.APP_PACKAGE}", "refresh", "query",
            ),
            catalog.calls,
        )
    }

    @Test
    fun retainsPartialWritesAndRecomputesTheRetry() = runBlocking {
        val first = entry("com.example.a")
        val second = entry("com.example.b")
        val payload = AppListPayload(listOf(first, second), emptyList())
        val params = AppListApply(listOf(first, second).map { AppListChangeKey(it.packageName, INSERT) })
        val catalog = MemoryCatalog()
        val sync = catalog.sync(mainCompanionInstalled = false)
        val providerError = RpcException(ErrorCode.UNAVAILABLE, "test catalogue write failed")
        catalog.beforeUpsert = { row -> if (row.packageName == second.packageName) throw providerError }

        val failure = runCatching { sync.apply(params) { payload } }.exceptionOrNull()

        assertSame(providerError, failure)
        assertEquals(listOf(first.toRow()), catalog.rows)
        assertEquals(listOf("query", "upsert:${first.packageName}", "upsert:${second.packageName}"), catalog.calls)

        catalog.beforeUpsert = {}
        catalog.calls.clear()
        val result = sync.apply(params) { payload }

        assertEquals(AppListSyncResult(synced = 2, inserted = 1, updated = 0, deleted = 0, rows = 2), result)
        assertEquals(listOf("query", "upsert:${second.packageName}", "refresh", "query"), catalog.calls)
        assertEquals(listOf(first.toRow(), second.toRow()), catalog.rows)
        assertFalse(catalog.rows.any { it.packageName == Endpoints.APP_PACKAGE })
    }

    @Test
    fun requiresAnAttachedSessionBeforeReadingTheUploadOrCatalogue() {
        val provider = MemoryCatalog()
        val unavailable = RpcException(ErrorCode.UNAVAILABLE, "test session unavailable")
        val sync = provider.sync(mainCompanionInstalled = false, requireAttachedMetadata = { throw unavailable })

        assertSame(unavailable, assertThrows(RpcException::class.java) { sync.plan { error("upload read") } })
        assertSame(unavailable, assertThrows(RpcException::class.java) {
            runBlocking { sync.apply(AppListApply(emptyList())) { error("upload read") } }
        })
        assertTrue(provider.calls.isEmpty())
    }

    private class MemoryCatalog(vararg initial: MdmRow) {
        val rows = initial.toMutableList()
        val calls = mutableListOf<String>()
        var beforeUpsert: (MdmRow) -> Unit = {}
        var afterRefresh: () -> Unit = {}

        fun sync(
            mainCompanionInstalled: Boolean,
            requireAttachedMetadata: () -> SelfRegistration.SelfMetadata = { METADATA },
        ) = AppListSync(
            requireAttachedMetadata = requireAttachedMetadata,
            queryAll = {
                calls += "query"
                rows.toList()
            },
            upsert = { row ->
                calls += "upsert:${row.packageName}"
                beforeUpsert(row)
                rows.removeAll { it.packageName == row.packageName }
                rows += row
            },
            delete = { packageName ->
                calls += "delete:$packageName"
                val before = rows.size
                rows.removeAll { it.packageName == packageName }
                before - rows.size
            },
            mainCompanionInstalled = { mainCompanionInstalled },
            refresh = {
                calls += "refresh"
                afterRefresh()
            },
        )
    }

    private fun entry(packageName: String, version: Int = 1) = AppListEntry(
        appId = 20L,
        name = packageName,
        iconUrl = "https://example.test/icon.png",
        packageName = packageName,
        downloadUrl = "https://example.test/app.apk",
        signature = "example-signature",
        md5 = "example-md5",
        size = 1024L,
        versionCode = version,
        versionName = "v$version",
        rating = 4.5,
        source = 4,
    )

    private companion object {
        val METADATA = SelfRegistration.SelfMetadata(17, "test build", "self-signature", "self-md5", 2048L)
    }
}
