package app.tekit.daemon.mdm

import android.content.ContentValues
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.Process
import app.tekit.daemon.system.ProviderClient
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
import app.tekit.protocol.RpcException
import app.tekit.protocol.WireJson
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

class AppListSyncInstrumentedTest {
    @get:Rule
    val timeout: Timeout = Timeout.seconds(30)

    @Test
    fun plansAndAppliesAnAndroidPipeUploadThroughTheCatalogue() = runBlocking {
        assertTrue(Process.myUid() >= 10_000)
        val fixture = Fixture(mainCompanionInstalled = true)
        val removed = "com.example.delete"
        val kept = "com.example.keep"
        val inserted = entry("com.example.insert")
        val updated = entry("com.example.update").copy(iconUrl = "", signature = "", md5 = "")
        fixture.provider.seed(removed)
        fixture.provider.seed(kept)
        fixture.provider.seed(updated.packageName)
        val payload = AppListPayload(listOf(inserted, updated), listOf(kept))
        val changes = listOf(
            AppListChangeKey(removed, DELETE),
            AppListChangeKey(inserted.packageName, INSERT),
            AppListChangeKey(updated.packageName, UPDATE),
        )

        val plan = upload(payload) { fixture.handlers.plan(listOf(it)) }

        assertEquals(2, plan.synced)
        assertEquals(changes, plan.entries.map { AppListChangeKey(it.packageName, it.change) })
        assertEquals(listOf("query"), fixture.provider.calls)
        assertTrue(fixture.provider.lastCursor!!.isClosed)

        val applied = upload(payload) { fixture.handlers.apply(AppListApply(changes), listOf(it)) }

        assertEquals(AppListSyncResult(synced = 2, inserted = 1, updated = 1, deleted = 1, rows = 4), applied)
        assertEquals(
            listOf(
                "query", "query", "delete:$removed", "update:${inserted.packageName}",
                "insert:${inserted.packageName}", "update:${updated.packageName}", "query",
                "update:${Endpoints.APP_PACKAGE}", "insert:${Endpoints.APP_PACKAGE}", "refresh", "query",
            ),
            fixture.provider.calls,
        )
        assertEquals(inserted.toRow(), fixture.catalog.queryByPackage(inserted.packageName))
        assertEquals(updated.toRow().copy(iconUrl = null), fixture.catalog.queryByPackage(updated.packageName))
        val self = fixture.catalog.queryByPackage(Endpoints.APP_PACKAGE)!!
        val borrowed = self.name to self.type
        assertTrue(borrowed in setOf("Existing entry" to 0, inserted.name to inserted.source))
        assertEquals(SelfRegistration.row(METADATA, borrowed), self)
        assertNull(fixture.catalog.queryByPackage(removed))
        val values = fixture.provider.rows.getValue(updated.packageName)
        assertEquals(COLUMNS.values.toSet() + "isLimitVersion", values.keySet())
        for (key in listOf("icon", "appSignature", "md5", "isLimitVersion")) {
            assertTrue(values.containsKey(key))
            assertNull(values.get(key))
        }
        assertTrue(fixture.provider.lastCursor!!.isClosed)
    }

    @Test
    fun propagatesProviderFailureAndRetriesOnlyTheRemainingChanges() = runBlocking {
        val fixture = Fixture()
        val inserted = entry("com.example.a")
        val removed = "com.example.b"
        fixture.provider.seed(removed)
        val payload = AppListPayload(listOf(inserted), emptyList())
        val params = AppListApply(
            listOf(AppListChangeKey(inserted.packageName, INSERT), AppListChangeKey(removed, DELETE)),
        )
        val providerError = RpcException(ErrorCode.UNAVAILABLE, "test provider unavailable")
        fixture.provider.deleteFailure = providerError

        val failure = runCatching {
            upload(payload) { fixture.handlers.apply(params, listOf(it)) }
        }.exceptionOrNull()

        assertSame(providerError, failure)
        assertEquals(setOf(inserted.packageName, removed), fixture.provider.rows.keys)
        assertEquals(
            listOf("query", "update:${inserted.packageName}", "insert:${inserted.packageName}", "delete:$removed"),
            fixture.provider.calls,
        )

        fixture.provider.deleteFailure = null
        fixture.provider.calls.clear()
        val applied = upload(payload) { fixture.handlers.apply(params, listOf(it)) }

        assertEquals(AppListSyncResult(synced = 1, inserted = 0, updated = 0, deleted = 1, rows = 1), applied)
        assertEquals(listOf("query", "delete:$removed", "refresh", "query"), fixture.provider.calls)
        assertEquals(setOf(inserted.packageName), fixture.provider.rows.keys)
    }

    @Test
    fun rejectsInvalidUploadsBeforeOpeningTheCatalogueAndReportsMissingCursor() = runBlocking {
        val fixture = Fixture()
        val entry = entry("com.example.duplicate")
        val malformed = AppListPayload(listOf(entry, entry), emptyList())
        val noDescriptor = assertThrows(RpcException::class.java) { fixture.handlers.plan(emptyList()) }
        val duplicate = runCatching {
            upload(malformed) { fixture.handlers.apply(AppListApply(emptyList()), listOf(it)) }
        }.exceptionOrNull() as RpcException

        assertEquals(ErrorCode.BAD_REQUEST, noDescriptor.code)
        assertEquals(ErrorCode.BAD_REQUEST, duplicate.code)
        assertTrue(duplicate.message.orEmpty().contains(entry.packageName))
        assertTrue(fixture.provider.calls.isEmpty())

        fixture.provider.returnNoCursor = true
        val noCursor = runCatching {
            upload(AppListPayload(listOf(entry), emptyList())) { fixture.handlers.plan(listOf(it)) }
        }.exceptionOrNull() as RpcException

        assertEquals(ErrorCode.INTERNAL, noCursor.code)
        assertTrue(noCursor.message.orEmpty().contains("returned no cursor"))
        assertEquals(listOf("query"), fixture.provider.calls)
    }

    @Test
    fun defaultsMissingAndNullCursorColumns() {
        val fixture = Fixture()
        val packageName = "com.example.partial"
        fixture.provider.seed(packageName)
        fixture.provider.columns = listOf("PACKAGE_NAME", "ICON", "APP_SIGNATURE", "VERSION_CODE")
        fixture.provider.rows.getValue(packageName).put("versionCode", "unexpected text")

        val row = fixture.catalog.queryByPackage(packageName)!!

        assertEquals(packageName, row.packageName)
        assertEquals(0L, row.appId)
        assertEquals(0, row.versionCode)
        assertEquals("", row.name)
        assertEquals("", row.signature)
        assertNull(row.iconUrl)
        assertTrue(fixture.provider.lastCursor!!.isClosed)
    }

    private class Fixture(mainCompanionInstalled: Boolean = false) {
        val provider = TestCatalogueProvider()
        val catalog = MdmCatalog(provider)
        val handlers = AppListHandlers(
            AppListSync(
                requireAttachedMetadata = { METADATA },
                queryAll = catalog::queryAll,
                upsert = catalog::upsert,
                delete = catalog::delete,
                mainCompanionInstalled = { mainCompanionInstalled },
                refresh = { provider.calls += "refresh" },
            ),
        )
    }

    private class TestCatalogueProvider : MdmCatalogAccess {
        val rows = linkedMapOf<String, ContentValues>()
        val calls = mutableListOf<String>()
        var lastCursor: MatrixCursor? = null
            private set
        var columns: List<String> = COLUMNS.keys.toList()
        var returnNoCursor = false
        var deleteFailure: RpcException? = null

        fun seed(packageName: String) {
            rows[packageName] = ContentValues().apply {
                put("packageName", packageName)
                put("name", "Existing entry")
                put("versionCode", 1)
            }
        }

        override fun <T> withProvider(block: (MdmCatalogCall) -> T): T = block(::call)

        private fun call(uri: Uri, method: String, args: ProviderClient.Args): Any? {
            assertEquals("content://com.iflytek.mdmservice.provider.AppInfoProvider/policy", uri.toString())
            assertNull(args.projection)
            val selected = args.selectionArgs?.single()
            assertEquals(selected?.let { "PACKAGE_NAME=?" }, args.selection)
            when (method) {
                "query" -> {
                    calls += selected?.let { "query:$it" } ?: "query"
                    if (returnNoCursor) return null
                    val queried = if (selected == null) rows.values else listOfNotNull(rows[selected])
                    val cursor = MatrixCursor(columns.toTypedArray())
                    for (values in queried) {
                        cursor.addRow(columns.map { values.get(COLUMNS.getValue(it)) })
                    }
                    lastCursor = cursor
                    return cursor
                }
                "update" -> {
                    val packageName = requireNotNull(selected)
                    val values = requireNotNull(args.values)
                    assertEquals(values.getAsString("packageName"), packageName)
                    calls += "update:$packageName"
                    if (packageName !in rows) return 0
                    rows.getValue(packageName).putAll(values)
                    return 1
                }
                "insert" -> {
                    assertNull(selected)
                    val values = requireNotNull(args.values)
                    val packageName = values.getAsString("packageName")
                    calls += "insert:$packageName"
                    assertNull(rows.put(packageName, ContentValues(values)))
                    return Uri.withAppendedPath(uri, "310")
                }
                "delete" -> {
                    val packageName = requireNotNull(selected)
                    calls += "delete:$packageName"
                    deleteFailure?.let { throw it }
                    return if (rows.remove(packageName) == null) 0 else 1
                }
                else -> error("unexpected catalogue operation $method")
            }
        }
    }

    private suspend fun <T> upload(payload: AppListPayload, handle: suspend (ParcelFileDescriptor) -> T): T {
        val bytes = ByteArrayOutputStream()
        GZIPOutputStream(bytes).use {
            it.write(WireJson.json.encodeToString(AppListPayload.serializer(), payload).toByteArray())
        }
        // These small fixtures fit in one pipe buffer.
        check(bytes.size() < 1024)
        val (read, write) = ParcelFileDescriptor.createPipe()
        return read.use {
            ParcelFileDescriptor.AutoCloseOutputStream(write).use { bytes.writeTo(it) }
            try {
                handle(read)
            } finally {
                assertTrue(read.fileDescriptor.valid())
            }
        }
    }

    private fun entry(packageName: String) = AppListEntry(
        appId = 5_000_000_000L,
        name = "Fresh entry",
        iconUrl = "https://example.test/icon.png",
        packageName = packageName,
        downloadUrl = "https://example.test/app.apk",
        signature = "test signature",
        md5 = "test digest",
        size = 6_000_000_000L,
        versionCode = 2,
        versionName = "2.0",
        rating = 4.25,
        source = 7,
    )

    private companion object {
        val METADATA = SelfRegistration.SelfMetadata(5, "test build", "sig", "md5", 100L)
        val COLUMNS = linkedMapOf(
            "APP_ID" to "appId",
            "NAME" to "name",
            "ICON" to "icon",
            "PACKAGE_NAME" to "packageName",
            "DOWNLOAD_URL" to "downloadUrl",
            "TYPE" to "type",
            "SIZE" to "size",
            "VERSION_CODE" to "versionCode",
            "VERSION_NAME" to "versionName",
            "APP_SIGNATURE" to "appSignature",
            "MD5" to "md5",
            "RATING" to "rating",
        )
    }
}
