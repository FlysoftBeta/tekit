package app.tekit.logs

import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LogViewTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var buffer: LogBuffer
    private lateinit var lines: LogLines

    @Before
    fun open() {
        buffer = LogBuffer.open(File(folder.root, "logbuffer"), 4L shl 20)
        lines = LogLines(buffer)
    }

    @After
    fun close() = buffer.close()

    private fun record(range: IntProgression) {
        buffer.record(range.map { LogRecord(it.toLong(), if (it % 10 == 0) LogLevel.ERROR else LogLevel.INFO, "a$it") })
        buffer.endSegment()
    }

    private fun kernel(vararg times: Int) = buffer.insert(
        LogSource.DMESG,
        LogRun(times.map { LogRecord(it.toLong(), LogLevel.WARN, "k$it") }, joinsPrevious = false, joinsNext = false),
    )

    private fun event(id: Long, from: Int, node: Int, to: Int): LogEvent {
        fun at(time: Int) = buffer.positionAt(time.toLong())!!
        return LogEvent(id, LogReason.MANUAL, null, 0, at(from), at(to), listOf(LogNode(node.toLong(), at(node))), false)
    }

    private fun LogView.text() = (0 until rowCount).map { index ->
        val row = row(index)
        if (row.gap) "gap" else lines.load(row)!!.text
    }

    private fun view(filter: LogFilter = LogFilter(), events: List<LogEvent> = emptyList()) =
        LogViewBuilder(buffer).build(filter, events)

    @Test
    fun `kernel lines are interleaved by time and stay on their side of a gap`() {
        record(1..3)
        record(101..103)
        kernel(2, 5, 99, 102, 200)
        assertEquals(
            listOf("a1", "k2", "a2", "a3", "k5", "gap", "k99", "a101", "k102", "a102", "a103", "k200"),
            view().text(),
        )
        assertEquals(listOf("k2", "k5", "gap", "k99", "k102", "k200"), view(LogFilter(setOf(LogSource.DMESG))).text())
        assertEquals(
            listOf("a1", "a2", "a3", "gap", "a101", "a102", "a103"),
            view(LogFilter(setOf(LogSource.LOGCAT))).text(),
        )
    }

    @Test
    fun `triggering lines pass every filter`() {
        record(1..50)
        val view = view(LogFilter(levels = setOf(LogLevel.ERROR)), listOf(event(1, 5, 15, 40)))
        assertEquals(listOf("a10", "a15", "a20", "a30", "a40", "a50"), view.text())
        val node = view.events.single().nodes.single()
        assertEquals(14, node)
        assertEquals(1, view.rowAt(node))
        assertEquals(2, view.rowAt(15))
        assertEquals(0..4, view.rowsBetween(0, 40))
    }

    @Test
    fun `a rebuild follows the live block`() {
        val builder = LogViewBuilder(buffer)
        buffer.record(listOf(LogRecord(1, null, "a1")))
        assertEquals(listOf("a1"), builder.build(LogFilter(), emptyList()).text())
        buffer.record(listOf(LogRecord(2, null, "a2")))
        assertEquals(listOf("a1", "a2"), builder.build(LogFilter(), emptyList()).text())
        assertEquals(listOf("a2"), builder.build(LogFilter(keywords = listOf("A2")), emptyList()).text())
    }

    @Test
    fun `an event's document holds its lines and reads at any offset`() {
        record(1..300)
        record(1_001..3_000)
        kernel(1_500, 2_999, 5_000)
        val event = event(1, 1_100, 1_200, 2_900)
        val view = LogViewBuilder(buffer).build(LogFilter(), listOf(event), only = event)
        val range = view.events.single().let { view.rowsBetween(it.start, it.end) }
        val document = LogDocument(view, range, lines)

        val all = ByteArrayOutputStream()
        val chunk = ByteArray(777)
        while (true) {
            val read = document.read(all.size().toLong(), chunk.size, chunk)
            if (read == 0) break
            all.write(chunk, 0, read)
        }
        val text = all.toString("UTF-8").trimEnd('\n').lines()
        assertEquals(document.size, all.size().toLong())
        assertEquals(1_802, text.size)
        assertEquals("a1100", text.first())
        assertEquals("a2900", text.last())
        assertTrue(text[400].endsWith("     kernel W k1500"))

        buffer.clear()
        val later = LogDocument(view, range, lines)
        assertTrue(later.size <= document.size)
        assertEquals(chunk.size, document.read(0, chunk.size, chunk))
    }

    @Test
    fun `bars keep order, overlap in lanes and map back to lines`() {
        record(1..1_000)
        record(2_001..2_100)
        val view = view(
            events = listOf(event(1, 1, 500, 600), event(2, 400, 700, 1_000), event(3, 2_001, 2_050, 2_100)),
        )
        val waterfall = LogWaterfall(view)
        val (a, b, c) = waterfall.bars
        assertEquals(listOf(0, 1, 0), listOf(a.lane, b.lane, c.lane))
        assertEquals(2, waterfall.laneCount)
        val gap = waterfall.gaps.single()
        assertEquals(gap.start, b.bottom, 0.01f)
        assertEquals(gap.endInclusive, c.top, 0.01f)
        assertEquals(waterfall.height, c.bottom, 0.01f)
        for (bar in waterfall.bars) {
            assertTrue(bar.top < bar.nodes.single() && bar.nodes.single() < bar.bottom)
            assertEquals(bar.event.nodes.single(), waterfall.indexAt(bar.nodes.single()))
        }
        assertEquals(1_000, waterfall.indexAt((gap.start + gap.endInclusive) / 2))
        val offsets = (0..1_100).map(waterfall::offsetOf)
        assertEquals(offsets.sorted(), offsets)
    }

    @Test
    fun `an empty buffer has no rows and no height`() {
        val view = view()
        assertEquals(0, view.rowCount)
        val waterfall = LogWaterfall(view)
        assertEquals(0f, waterfall.height)
        assertEquals(0, waterfall.indexAt(10f))
        assertEquals(0f, waterfall.offsetOf(0))
    }
}
