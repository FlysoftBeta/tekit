package app.tekit.logs

import java.io.File
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LogBufferTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val file get() = File(folder.root, "logbuffer")

    private fun open(blocks: Int = 64) = LogBuffer.open(file, blocks * BLOCK)

    private fun lines(range: IntRange, width: Int = 0) =
        range.map { LogRecord(it.toLong(), LogLevel.INFO, "line $it ".padEnd(width, 'x')) }

    private fun LogBuffer.all(source: LogSource = LogSource.LOGCAT) =
        blocks(source).flatMap { read(source, it.order) }

    private fun LogBuffer.gaps() = blocks(LogSource.LOGCAT).count { it.gapBefore }

    private fun event(id: Long, start: LogPosition, end: LogPosition, color: Int = 0, open: Boolean = false) =
        LogEvent(id, LogReason.KEYWORD, "key", color, start, end, listOf(LogNode(end.block, end)), open)

    @Test
    fun `records and events survive reopening`() {
        val records = listOf(
            LogRecord(5, LogLevel.ERROR, "错误 one"),
            LogRecord(3, null, "--------- beginning of main"),
            LogRecord(9, LogLevel.FATAL, "", approximate = true),
        )
        val event: LogEvent
        open().use { buffer ->
            buffer.record(records)
            event = event(1, buffer.positionAt(0)!!, buffer.lastPosition()!!, open = true)
            buffer.saveEvents(listOf(event))
        }

        open().use { buffer ->
            assertEquals(records, buffer.all())
            assertEquals(listOf(event.copy(open = false)), buffer.events())
        }
    }

    @Test
    fun `separate segments show a gap and a continued one does not`() {
        open().use { buffer ->
            buffer.record(lines(1..10))
            buffer.endSegment()
            buffer.record(lines(50..60))
            assertEquals(1, buffer.gaps())
            buffer.endSegment()
            buffer.fill(lines(55..60))
            buffer.record(lines(61..70))
            assertEquals(1, buffer.gaps())
            assertEquals(lines(1..10) + lines(50..70), buffer.all())
        }
    }

    @Test
    fun `a longer lookback fills an older gap without copying stored lines`() {
        open().use { buffer ->
            buffer.record(lines(1..100))
            buffer.endSegment()
            buffer.fill(lines(901..1000))
            buffer.record(lines(1001..1010))
            assertEquals(1, buffer.gaps())

            buffer.fill(lines(50..1010))

            assertEquals(lines(1..1010), buffer.all())
            assertEquals(0, buffer.gaps())
            buffer.record(lines(1011..1012))
        }
        open().use { buffer ->
            assertEquals(lines(1..1012), buffer.all())
            assertEquals(0, buffer.gaps())
        }
    }

    @Test
    fun `a partial lookback keeps the gap in front of it`() {
        open().use { buffer ->
            buffer.record(lines(1..100))
            buffer.endSegment()
            buffer.record(lines(901..1000))
            buffer.fill(lines(500..1000))
            assertEquals(lines(1..100) + lines(500..1000), buffer.all())
            assertEquals(1, buffer.gaps())
        }
    }

    @Test
    fun `equal times at a segment edge are told apart by text`() {
        fun at(text: String) = LogRecord(7, LogLevel.INFO, text)
        open().use { buffer ->
            buffer.record(listOf(at("a"), at("b")))
            buffer.endSegment()
            buffer.fill(listOf(at("a"), at("b"), at("b"), at("c")))
            assertEquals(listOf("a", "b", "b", "c"), buffer.all().map { it.text })
            assertEquals(0, buffer.gaps())
        }
    }

    @Test
    fun `a full buffer drops whole blocks from the oldest end`() {
        open(blocks = 8).use { buffer ->
            buffer.record(lines(1..2_000, width = 200))
            val kept = buffer.all()
            assertEquals(lines(kept.first().time.toInt()..2_000, width = 200), kept)
            assertTrue(kept.first().time > 1)
            buffer.flush()
            assertTrue(file.length() <= 9 * BLOCK)
        }
    }

    @Test
    fun `a lookback larger than the buffer keeps its newest lines`() {
        open(blocks = 8).use { buffer ->
            buffer.fill(lines(1..2_000, width = 200))
            buffer.record(lines(2_001..2_001, width = 200))
            val kept = buffer.all()
            assertEquals(lines(kept.first().time.toInt()..2_001, width = 200), kept)
        }
    }

    @Test
    fun `an event loses its dropped start and disappears with its last line`() {
        open(blocks = 8).use { buffer ->
            buffer.record(lines(1..20, width = 200))
            buffer.endSegment()
            val gone = event(1, buffer.positionAt(1)!!, buffer.lastPosition()!!)
            buffer.record(lines(21..40, width = 200))
            val start = buffer.lastPosition()!!
            buffer.record(lines(41..2_000, width = 200))
            buffer.saveEvents(listOf(gone, event(2, start, buffer.lastPosition()!!)))

            val left = buffer.events().single()
            assertEquals(2, left.id)
            assertEquals(LogPosition(buffer.blocks(LogSource.LOGCAT).first().order, 0), left.start)
        }
    }

    @Test
    fun `resizing keeps the newest lines and the live segment`() {
        open(blocks = 64).use { buffer ->
            buffer.record(lines(1..2_000, width = 200))
            buffer.saveEvents(listOf(event(1, buffer.positionAt(1_900)!!, buffer.lastPosition()!!)))
            buffer.resize(10 * BLOCK)
            buffer.record(lines(2_001..2_100, width = 200))
            buffer.flush()
            assertTrue(file.length() <= 11 * BLOCK)
            val kept = buffer.all()
            assertEquals(lines(kept.first().time.toInt()..2_100, width = 200), kept)
            assertEquals(1, buffer.events().size)
            buffer.resize(64 * BLOCK)
            buffer.record(lines(2_101..3_000, width = 200))
            assertEquals(lines(kept.first().time.toInt()..3_000, width = 200), buffer.all())
        }
        open(blocks = 64).use { assertEquals(3_000, it.all().last().time) }
    }

    @Test
    fun `the event table spans blocks and keeps the newest generation`() {
        open().use { buffer ->
            buffer.record(lines(1..10))
            val position = buffer.lastPosition()!!
            repeat(5) { round -> buffer.saveEvents((1L..400L + round).map { event(it, position, position) }) }
        }
        open().use { assertEquals(404, it.events().size) }
    }

    @Test
    fun `a damaged block reads as empty and leaves the others`() {
        open().use { it.record(lines(1..200, width = 200)) }
        val bytes = file.readBytes()
        bytes[BLOCK.toInt() + 500] = (bytes[BLOCK.toInt() + 500] + 1).toByte()
        file.writeBytes(bytes)
        open().use { buffer ->
            assertEquals(200L, buffer.all().last().time)
            assertTrue(buffer.all().size in 1..199)
        }
    }

    @Test
    fun `a line longer than a block is cut at a character boundary`() {
        open().use { buffer ->
            buffer.record(listOf(LogRecord(1, null, "日".repeat(20_000))))
            val text = buffer.all().single().text
            assertTrue(text.length > 5_000)
            assertTrue(text.all { it == '日' })
        }
    }

    @Test
    fun `clearing empties the file and recording goes on`() {
        open().use { buffer ->
            buffer.record(lines(1..500))
            buffer.clear()
            assertEquals(emptyList<LogRecord>(), buffer.all())
            buffer.record(lines(501..510))
            assertEquals(lines(501..510), buffer.all())
        }
        open().use { assertEquals(lines(501..510), it.all()) }
    }

    @Test
    fun `kernel lines have their own timeline`() {
        open().use { buffer ->
            buffer.record(lines(1..10))
            buffer.insert(LogSource.DMESG, LogRun(lines(5..8), joinsPrevious = false, joinsNext = false))
            buffer.insert(LogSource.DMESG, LogRun(lines(1..2), joinsPrevious = false, joinsNext = false))
            assertEquals(lines(1..2) + lines(5..8), buffer.all(LogSource.DMESG))
            assertEquals(lines(1..10), buffer.all())
        }
    }

    @Test
    fun `another kind of file is refused and left alone`() {
        val content = "x".repeat(40_000)
        file.writeText(content)
        assertThrows(IOException::class.java) { open() }
        assertEquals(content, file.readText())
    }

    @Test
    fun `overlapping and neighbouring events get different colors`() {
        val events = mutableListOf<LogEvent>()
        fun add(start: Long, end: Long) {
            val color = LogEventColors.next(events, LogPosition(start, 0))
            events += event(events.size + 1L, LogPosition(start, 0), LogPosition(end, 0), color)
        }
        repeat(6) { add(0, 10) }
        assertEquals(6, events.map { it.color }.distinct().size)
        repeat(20) { add(20L + it, 20L + it) }
        events.zipWithNext().forEach { (a, b) -> assertNotEquals(a.color, b.color) }
        assertFalse(events.any { it.color !in 0 until LogEventColors.COUNT })
    }

    private companion object {
        const val BLOCK = 16L * 1024
    }
}
