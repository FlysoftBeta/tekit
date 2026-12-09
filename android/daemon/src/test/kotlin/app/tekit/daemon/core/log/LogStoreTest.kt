package app.tekit.daemon.core.log

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.LogItem
import app.tekit.protocol.LogKind
import app.tekit.protocol.RpcException
import app.tekit.protocol.WireJson
import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LogStoreTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun store() = LogStore(folder.newFolder("items"))

    private fun LogStore.save(id: String, closedAt: Long? = 2_000, logcat: String = "") {
        createItem(id)
        file(id, LogKind.LOGCAT).writeText(logcat)
        writeMeta(LogItem(id, LogStore.idTime(id)!!, closedAt, listOf("BOOT"), 0, 0))
    }

    @Test
    fun `a meta round trips through the strict codec`() {
        val item = LogItem("1000-1", 1_000, null, listOf("BOOT", "KEYWORD:FATAL EXCEPTION"), 12, 3)
        val text = WireJson.json.encodeToString(LogItem.serializer(), item)
        assertEquals(item, WireJson.json.decodeFromString(LogItem.serializer(), text))
    }

    @Test
    fun `items list newest first with the sizes of their files`() {
        val store = store()
        store.save("1000-1", logcat = "ab")
        store.save("3000-2", logcat = "abcd")
        store.file("3000-2", LogKind.DMESG).writeText("xyz")
        val items = store.list()
        assertEquals(listOf("3000-2", "1000-1"), items.map { it.id })
        assertEquals(4, items[0].logcatBytes)
        assertEquals(3, items[0].dmesgBytes)
        assertEquals(2, items[1].logcatBytes)
    }

    @Test
    fun `an item without a readable meta is skipped`() {
        val store = store()
        store.save("1000-1")
        store.createItem("2000-2")
        val broken = store.createItem("3000-3")
        File(broken.parentFile, "meta.json").writeText("{")
        assertEquals(listOf("1000-1"), store.list().map { it.id })
    }

    @Test
    fun `delete removes the item and reports a missing one`() {
        val store = store()
        store.save("1000-1")
        store.delete("1000-1")
        assertTrue(store.list().isEmpty())
        assertEquals(ErrorCode.NOT_FOUND, assertThrows(RpcException::class.java) { store.delete("1000-1") }.code)
    }

    @Test
    fun `an id that is not a generated one is refused`() {
        val store = store()
        for (id in listOf("../x", "1000", "1000-1/../..", "")) {
            assertEquals(ErrorCode.BAD_REQUEST, assertThrows(RpcException::class.java) { store.delete(id) }.code)
        }
    }

    @Test
    fun `sweep deletes items older than the retention and keeps the named one`() {
        val store = store()
        val now = TimeUnit.DAYS.toMillis(100)
        val day = TimeUnit.DAYS.toMillis(1)
        store.save("${now - 8 * day}-1")
        store.save("${now - 8 * day}-2")
        store.save("${now - 2 * day}-3")
        assertEquals(1, store.sweep(retentionDays = 7, now = now, keep = "${now - 8 * day}-2"))
        assertEquals(listOf("${now - 2 * day}-3", "${now - 8 * day}-2"), store.list().map { it.id })
    }

    @Test
    fun `the retention cutoff keeps at least one day`() {
        val now = TimeUnit.DAYS.toMillis(10)
        assertEquals(now - TimeUnit.DAYS.toMillis(1), LogStore.retentionCutoff(now, 0))
        assertEquals(now - TimeUnit.DAYS.toMillis(7), LogStore.retentionCutoff(now, 7))
    }

    @Test
    fun `an item left open by a previous instance is closed`() {
        val store = store()
        store.save("1000-1", closedAt = null, logcat = "line")
        assertNull(store.list().single().closedAt)
        store.closeAbandoned()
        assertFalse(store.list().single().closedAt == null)
    }

    @Test
    fun `ids sort by time`() {
        val store = store()
        assertEquals("5-1", store.newId(5))
        assertEquals("6-2", store.newId(6))
        assertEquals(6L, LogStore.idTime("6-2"))
        assertNull(LogStore.idTime("x-1"))
    }
}
