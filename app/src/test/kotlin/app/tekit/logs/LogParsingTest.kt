package app.tekit.logs

import java.time.Instant
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LogParsingTest {
    private fun parser(now: String) = LogcatParser({ Instant.parse(now).toEpochMilli() }, { ZoneOffset.UTC })

    private fun time(text: String) = Instant.parse(text).toEpochMilli()

    @Test
    fun `logcat lines get their time and level`() {
        val parser = parser("2026-12-14T08:00:00Z")
        val line = "12-14 07:03:32.123  2933  2940 W Tag     : text"
        assertEquals(LogRecord(time("2026-12-14T07:03:32.123Z"), LogLevel.WARN, line), parser.parse(line))
        assertEquals(LogRecord(time("2026-12-14T07:03:32.123Z"), null, "\tat x"), parser.parse("\tat x"))
    }

    @Test
    fun `a date ahead of now belongs to the previous year`() {
        val record = parser("2027-01-01T00:00:10Z").parse("12-31 23:59:59.000  1  2 I a: b")
        assertEquals(time("2026-12-31T23:59:59Z"), record!!.time)
        val leap = parser("2029-01-01T00:00:10Z").parse("02-29 23:59:59.000  1  2 I a: b")
        assertEquals(time("2028-02-29T23:59:59Z"), leap!!.time)
    }

    @Test
    fun `buffer headers and logd's kernel lines are skipped`() {
        val parser = parser("2026-12-14T13:00:00Z")
        assertNull(parser.parse("--------- beginning of kernel"))
        assertNull(parser.parse("12-14 12:03:11.999     0     0 I         : Initializing cgroup subsys cpu"))
    }

    @Test
    fun `raw kernel lines carry level and uptime`() {
        val lines = KernelLines.parse(
            sequenceOf("torn", "<3>[   34.110843] ieee80211 phy0: hw scan", "more", "<14>[ 1034.481832] probe"),
        )
        assertEquals(
            listOf(
                KernelLine(34_110, LogLevel.ERROR, "[   34.110843] ieee80211 phy0: hw scan"),
                KernelLine(34_110, LogLevel.ERROR, "more"),
                KernelLine(1_034_481, LogLevel.INFO, "[ 1034.481832] probe"),
            ),
            lines,
        )
    }

    private fun kernel(uptime: Long, text: String = "x") = KernelLine(uptime, null, text)

    @Test
    fun `kernel time is the sampled offset while the device never slept`() {
        val clock = KernelClock().apply { sample(uptime = 5_000, elapsed = 5_100, wall = 1_005_000) }
        val record = clock.convert(listOf(kernel(2_000))).single()
        assertEquals(1_002_000, record.time)
        assertFalse(record.approximate)
    }

    @Test
    fun `a sleep between two samples moves only the lines after it`() {
        val clock = KernelClock()
        for (uptime in 0L..10_000L step 1_000) clock.sample(uptime, uptime, 1_000_000 + uptime)
        for (uptime in 11_000L..20_000L step 1_000) clock.sample(uptime, uptime + 60_000, 1_060_000 + uptime)
        val (early, between, late) = clock.convert(listOf(kernel(4_500), kernel(10_200), kernel(15_500)))
        assertEquals(LogRecord(1_004_500, null, "x"), early)
        assertTrue(between.approximate)
        assertEquals(LogRecord(1_075_500, null, "x"), late)
    }

    @Test
    fun `suspend lines align the time before the first sample`() {
        val exit = time("2026-12-14T07:00:00.500Z")
        val clock = KernelClock().apply { sample(uptime = 90_000, elapsed = 990_000, wall = exit + 800_000) }
        val lines = clock.convert(
            listOf(
                kernel(1_000),
                kernel(9_000, "PM: suspend entry 2026-12-14 06:50:00.250000000 UTC"),
                kernel(10_000, "PM: suspend exit 2026-12-14 07:00:00.500000000 UTC"),
                kernel(12_000),
            ),
        )
        assertEquals(time("2026-12-14T06:49:52.250Z"), lines[0].time)
        assertEquals(exit, lines[2].time)
        assertEquals(exit + 2_000, lines[3].time)
    }

    @Test
    fun `lines before the first sample are approximate after an unknown sleep`() {
        val clock = KernelClock().apply { sample(uptime = 5_000, elapsed = 65_000, wall = 1_065_000) }
        assertTrue(clock.convert(listOf(kernel(2_000))).single().approximate)
    }
}
