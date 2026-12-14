package app.tekit.logs

import app.tekit.state.LogCollectConfig
import app.tekit.state.LogWindow
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LogSessionTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var buffer: LogBuffer
    private lateinit var session: LogSession

    @Before
    fun open() {
        buffer = LogBuffer.open(File(folder.root, "logbuffer"), 4L shl 20)
        session = LogSession(buffer)
        session.configure(config())
    }

    @After
    fun close() = buffer.close()

    private fun config(boot: Boolean = false, aBefore: Int? = 100) = LogCollectConfig(
        enabled = true,
        bootTrigger = boot,
        keywords = listOf("AAA", "BBB"),
        windows = mapOf(
            "KEYWORD:AAA" to LogWindow(aBefore, 100),
            "KEYWORD:BBB" to LogWindow(300, 200),
            "BOOT" to LogWindow(50, 100),
        ),
    )

    private fun line(number: Int, text: String = "") = LogRecord(number.toLong(), null, "$number $text")

    private fun feed(range: IntRange, marks: Map<Int, String> = emptyMap()) =
        range.forEach { session.onLine(line(it, marks[it].orEmpty())) }

    private fun stored(source: LogSource = LogSource.LOGCAT) =
        buffer.blocks(source).flatMap { buffer.read(source, it.order) }.map { it.time.toInt() }

    private fun at(position: LogPosition) =
        buffer.read(LogSource.LOGCAT, position.block)[position.line].time.toInt()

    private fun LogEvent.shape() = Triple(at(start), nodes.map { at(it.position) }, at(end))

    @Test
    fun `nothing is stored until a trigger`() {
        feed(1..500)
        assertEquals(emptyList<Int>(), stored())
        feed(501..1_000, mapOf(501 to "AAA"))
        assertEquals((401..601).toList(), stored())
        val event = session.events().single()
        assertEquals(Triple(401, listOf(501), 601), event.shape())
        assertFalse(event.open)
    }

    @Test
    fun `overlapping events share lines and the longest one ends recording`() {
        feed(1..2_000, mapOf(1_000 to "AAA", 1_050 to "BBB"))
        assertEquals((750..1_250).toList(), stored())
        assertEquals(
            listOf(Triple(900, listOf(1_000), 1_100), Triple(750, listOf(1_050), 1_250)),
            session.events().map { it.shape() },
        )
        assertEquals(2, session.events().map { it.color }.distinct().size)
        assertEquals(0, buffer.blocks(LogSource.LOGCAT).count { it.gapBefore })
    }

    @Test
    fun `a repeated trigger extends its open event`() {
        feed(1..1_000, mapOf(300 to "AAA", 350 to "AAA", 700 to "AAA"))
        assertEquals(
            listOf(Triple(200, listOf(300, 350), 450), Triple(600, listOf(700), 800)),
            session.events().map { it.shape() },
        )
        assertEquals(1, buffer.blocks(LogSource.LOGCAT).count { it.gapBefore })
    }

    @Test
    fun `a wider lookback fills the gap another event left`() {
        feed(1..1_500, mapOf(800 to "AAA", 1_150 to "BBB"))
        assertEquals((700..1_350).toList(), stored())
        assertEquals(0, buffer.blocks(LogSource.LOGCAT).count { it.gapBefore })
    }

    @Test
    fun `a whole buffer lookback is completed from a dump`() {
        session.configure(config(aBefore = null))
        feed(15_000..30_000, mapOf(30_000 to "AAA"))
        feed(30_001..30_020)
        val request = session.takeDumpRequests().single()
        session.extend(request, (1..30_010).map { line(it, if (it == 30_000) "AAA" else "") })
        feed(30_021..30_200)
        assertEquals((1..30_100).toList(), stored())
        assertEquals(Triple(1, listOf(30_000), 30_100), session.events().single().shape())
        assertEquals(Long.MIN_VALUE, session.takeKernelRanges().single().first)
    }

    @Test
    fun `a reopened stream stores its backlog once`() {
        val backlog = (1..1_000).map { line(it, if (it == 200) "AAA" else if (it == 950) "BBB" else "") }
        session.configure(config(boot = true))
        session.begin(backlog, bootTime = 1)
        feed(1_001..1_010)
        assertEquals(
            listOf(LogReason.KEYWORD, LogReason.KEYWORD, LogReason.BOOT),
            session.events().map { it.reason },
        )
        assertTrue(session.events()[1].open)
        session.end()
        val before = stored()
        assertEquals((100..300) + (650..1_010), before)

        session = LogSession(buffer)
        session.configure(config(boot = true))
        session.begin(backlog + (1_001..1_020).map { line(it) }, bootTime = 1)
        assertEquals(before, stored())
        assertEquals(3, session.events().size)
        assertFalse(session.isRecording)
    }

    @Test
    fun `manual capture needs a line`() {
        assertFalse(session.captureNow())
        feed(1..10)
        assertTrue(session.captureNow())
        assertEquals((1..10).toList(), stored())
    }

    @Test
    fun `kernel lines are stored once and only inside events`() {
        feed(1..450, mapOf(400 to "AAA"))
        assertTrue(session.isRecording)
        val ranges = session.takeKernelRanges()
        val kernel = (290..420 step 10).map { line(it) }
        session.onKernelLines(ranges, kernel)
        session.onKernelLines(ranges, kernel + line(430))
        assertEquals((300..430 step 10).toList(), stored(LogSource.DMESG))
        feed(451..600)
        assertEquals(listOf(300L..500L), session.takeKernelRanges())
        assertEquals(emptyList<LongRange>(), session.takeKernelRanges())
    }

    @Test
    fun `clearing during an event stops it`() {
        feed(1..450, mapOf(400 to "AAA"))
        session.clear()
        feed(451..600)
        assertEquals(emptyList<Int>(), stored())
        assertEquals(emptyList<LogEvent>(), session.events())
        assertFalse(session.isRecording)
    }
}
