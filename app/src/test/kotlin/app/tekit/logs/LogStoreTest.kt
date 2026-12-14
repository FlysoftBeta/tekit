package app.tekit.logs

import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LogStoreTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun store() = LogStore(File(folder.root, "logs"))

    private fun item(
        id: String,
        startedAt: Long = LogStore.idTime(id)!!,
        closedAt: Long? = startedAt + 1_000,
        reason: LogReason = LogReason.BOOT,
        trigger: String? = null,
        preset: String? = null,
    ) = LogItem(id, reason, trigger, startedAt, closedAt, listOf("keyword"), preset)

    private fun LogStore.save(
        item: LogItem,
        logcat: String = "",
        dmesg: String = "",
    ) {
        createItem(item.id)
        appendLogcat(item.id, logcat.toByteArray())
        writeDmesg(item.id, dmesg.toByteArray())
        writeMeta(item)
    }

    @Test
    fun `a meta round trips through the strict codec`() {
        val item = LogItem(
            id = "1000-1",
            reason = LogReason.KEYWORD,
            trigger = "fatal exception",
            startedAt = 1_000,
            closedAt = null,
            keywords = listOf("fatal exception", "ANR"),
            preset = null,
        )

        assertEquals(item, LogMetaCodec.decode(LogMetaCodec.encode(item)))
    }

    @Test
    fun `a keyword item keeps its keyword and a preset item its preset`() {
        val keyword = item("1000-1", reason = LogReason.KEYWORD, trigger = "crash")
        val preset = item("2000-2", reason = LogReason.PRESET, trigger = "CRASH", preset = "CRASH")

        assertEquals(keyword, LogMetaCodec.decode(LogMetaCodec.encode(keyword)))
        assertEquals(preset, LogMetaCodec.decode(LogMetaCodec.encode(preset)))
    }

    @Test
    fun `an unknown field is rejected`() {
        val record = record(item("1000-1"))
        val text = JsonObject(record + ("unexpected" to JsonPrimitive(true))).toString()

        val error = assertThrows(IllegalArgumentException::class.java) { LogMetaCodec.decode(text) }

        assertTrue(error.message!!.contains("unexpected"))
    }

    @Test
    fun `an unknown item field is rejected`() {
        val record = record(item("1000-1"))
        val item = record.getValue("item").jsonObject + ("unexpected" to JsonPrimitive(1))
        val text = JsonObject(record + ("item" to JsonObject(item))).toString()

        val error = assertThrows(IllegalArgumentException::class.java) { LogMetaCodec.decode(text) }

        assertTrue(error.message!!.contains("unexpected"))
    }

    @Test
    fun `a missing required field is rejected`() {
        val record = record(item("1000-1"))
        val text = JsonObject(record - "version").toString()

        assertThrows(IllegalArgumentException::class.java) { LogMetaCodec.decode(text) }
    }

    @Test
    fun `a version other than one is rejected`() {
        val record = record(item("1000-1"))
        val text = JsonObject(record + ("version" to JsonPrimitive(2))).toString()

        val error = assertThrows(IllegalArgumentException::class.java) { LogMetaCodec.decode(text) }

        assertTrue(error.message!!.contains("version 2"))
    }

    @Test
    fun `items list newest first`() {
        val store = store()
        store.save(item("1000-1"), logcat = "ab")
        store.save(item("3000-2"), logcat = "abcd")

        assertEquals(listOf("3000-2", "1000-1"), store.list().map { it.id })
    }

    @Test
    fun `logcat is appended and dmesg is replaced`() {
        val store = store()
        store.createItem("1000-1")

        store.appendLogcat("1000-1", "one\n".toByteArray())
        store.appendLogcat("1000-1", "two\n".toByteArray())
        store.writeDmesg("1000-1", "kernel".toByteArray())

        assertEquals("one\ntwo\n", store.logcatFile("1000-1").readText())
        assertEquals("kernel", store.dmesgFile("1000-1").readText())
    }

    @Test
    fun `readLines returns the tail and reports truncation`() {
        val store = store()
        store.save(item("1000-1"), logcat = "1\n2\n3\n")

        assertEquals(
            LogText(listOf(LogLine(1, "2", null), LogLine(2, "3", null)), omitted = 1),
            store.readLines("1000-1", LogKind.LOGCAT, 2),
        )
        assertEquals(3, store.readLines("1000-1", LogKind.LOGCAT, 10).lines.size)
        assertEquals(LogText(emptyList()), store.readLines("2000-2", LogKind.DMESG, 10))
    }

    @Test
    fun `readLines keeps the trigger line of a file longer than the limit`() {
        val store = store()
        store.save(item("1000-1"), logcat = (0 until 100).joinToString("\n"))

        val text = store.readLines("1000-1", LogKind.LOGCAT, 10, triggerLine = 3)

        assertEquals(listOf(0, 1, 2, 3, 4, 95, 96, 97, 98, 99), text.lines.map { it.number })
        assertEquals(90, text.omitted)
        assertEquals(5, text.omittedAt)
    }

    @Test
    fun `readLines filters by level and by any keyword and keeps the trigger line`() {
        val store = store()
        fun line(level: Char, message: String) = "12-14 10:00:00.000  1000  1001 $level Tag: $message"
        val lines = listOf(
            "--------- beginning of main",
            line('E', "alpha"),
            line('I', "Beta"),
            line('W', "gamma"),
            line('E', "Beta"),
        )
        store.save(item("1000-1"), logcat = lines.joinToString("\n"))
        fun numbers(filter: LogFilter, triggerLine: Int? = null) =
            store.readLines("1000-1", LogKind.LOGCAT, 10, filter, triggerLine).lines.map { it.number }

        assertEquals(listOf(1, 4), numbers(LogFilter(levels = setOf(LogLevel.ERROR))))
        assertEquals(listOf(1, 2, 4), numbers(LogFilter(keywords = listOf("ALPHA", "beta"))))
        assertEquals(listOf(4), numbers(LogFilter(setOf(LogLevel.ERROR), listOf("beta"))))
        assertEquals(listOf(3, 4), numbers(LogFilter(setOf(LogLevel.ERROR), listOf("beta")), triggerLine = 3))
    }

    @Test
    fun `a search needs every term in the label or the files`() {
        val store = store()
        store.save(item("1000-1"), logcat = "one Alpha\ntwo\n", dmesg = "kernel panic\n")

        assertTrue(store.contains("1000-1", "label", listOf("alpha", "PANIC", "label")))
        assertFalse(store.contains("1000-1", "label", listOf("alpha", "missing")))
    }

    @Test
    fun `private items are moved in and foreign directories stay untouched`() {
        val private = File(folder.root, "private")
        LogStore(File(private, "items")).save(item("1000-1"), logcat = "line")
        val store = store()
        val foreign = File(folder.root, "logs/notes").apply { mkdirs() }

        store.importFrom(private)
        assertEquals(listOf("1000-1"), store.list().map { it.id })
        assertEquals("line", store.logcatFile("1000-1").readText())
        assertTrue(File(private, "items").list()!!.isEmpty())

        store.clear()
        assertTrue(store.list().isEmpty())
        assertTrue(foreign.isDirectory)
    }

    @Test
    fun `a meta without a trigger line is read`() {
        val record = record(item("1000-1"))
        val item = JsonObject(record.getValue("item").jsonObject - "triggerLine")

        assertNull(LogMetaCodec.decode(JsonObject(record + ("item" to item)).toString()).triggerLine)
    }

    @Test
    fun `delete removes the item and reports a missing one`() {
        val store = store()
        store.save(item("1000-1"))

        store.delete("1000-1")

        assertTrue(store.list().isEmpty())
        assertThrows(IOException::class.java) { store.delete("1000-1") }
    }

    @Test
    fun `an id that is not a generated one is refused`() {
        val store = store()
        for (id in listOf("../x", "1000", "1000-1/../..", "")) {
            assertThrows(IllegalArgumentException::class.java) { store.delete(id) }
        }
    }

    @Test
    fun `sweep deletes expired items and keeps the named open one`() {
        val store = store()
        val now = TimeUnit.DAYS.toMillis(100)
        val day = TimeUnit.DAYS.toMillis(1)
        val oldKept = "${now - 8 * day}-2"
        store.save(item("${now - 8 * day}-1"))
        store.save(item(oldKept))
        store.save(item("${now - 2 * day}-3"))

        assertEquals(1, store.sweep(retentionDays = 7, now = now, keep = setOf(oldKept)))

        assertEquals(
            listOf("${now - 2 * day}-3", oldKept),
            store.list().map { it.id },
        )
    }

    @Test
    fun `the retention cutoff keeps at least one day`() {
        val now = TimeUnit.DAYS.toMillis(10)

        assertEquals(now - TimeUnit.DAYS.toMillis(1), LogStore.retentionCutoff(0, now))
        assertEquals(now - TimeUnit.DAYS.toMillis(7), LogStore.retentionCutoff(7, now))
    }

    @Test
    fun `an item a previous process left open is closed`() {
        val store = store()
        store.save(item("1000-1", closedAt = null), logcat = "line")
        assertNull(store.list().single().closedAt)

        store.closeAbandoned()

        assertNotNull(store.list().single().closedAt)
    }

    @Test
    fun `clear removes closed items but keeps the named open ones`() {
        val store = store()
        store.save(item("1000-1"))
        store.save(item("2000-2", closedAt = null))

        store.clear(keep = setOf("2000-2"))

        assertEquals(listOf("2000-2"), store.list().map { it.id })
    }

    @Test
    fun `ids sort by time and are generated in sequence`() {
        val store = store()

        assertEquals("5-1", store.newId(5))
        assertEquals("6-2", store.newId(6))
        assertEquals(6L, LogStore.idTime("6-2"))
        assertNull(LogStore.idTime("x-1"))
    }

    private fun record(item: LogItem): JsonObject =
        Json.parseToJsonElement(LogMetaCodec.encode(item)).jsonObject
}
