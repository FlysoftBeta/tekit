package app.tekit.focus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZonedDateTime

class UsageScheduleTest {
    @Test
    fun defaultsPartitionEveryMinuteOfTheDay() {
        val schedule = UsageSchedule()
        val midnight = ZonedDateTime.parse("2027-01-02T00:00:00+08:00")
        val idlePeriods = listOf(0 until 440, 720 until 870, 1050 until 1110, 1290 until 1440)
        for (minute in 0 until DAY_MINUTES) {
            val period = schedule.at(midnight.plusMinutes(minute.toLong()))
            val autoPause = idlePeriods.any { minute in it }
            assertEquals(autoPause, period.autoPause)
            assertEquals(!autoPause, period.requireFocus)
            assertEquals(15, period.idleMinutes)
        }
    }

    @Test
    fun editsKeepOneBoundaryBetweenTwoPeriods() {
        val schedule = UsageSchedule()
        val split = schedule.split(90)
        val period = split.periods[1]
        assertEquals(schedule.periods.first().copy(start = 90), period)
        val edit = split.edit(90, period.copy(start = 120, name = "Night", idleMinutes = 19))
        assertEquals(period.copy(start = 120, name = "Night", idleMinutes = 19), edit.periods[1])
        assertEquals(edit, edit.edit(120, period.copy(start = 440)))
        assertEquals(edit, edit.split(0))
        assertEquals(edit, edit.merge(0))
        assertEquals(schedule, edit.merge(120))
    }

    @Test
    fun nextBoundaryHandlesClockChangesAndMidnight() {
        val schedule = UsageSchedule().split(90).split(150)
        val spring = ZonedDateTime.parse("2027-03-14T01:55:00-05:00[America/New_York]")
        val fall = ZonedDateTime.parse("2027-11-07T01:55:00-04:00[America/New_York]")
        assertEquals(spring.plusMinutes(5).toInstant(), schedule.nextBoundary(spring))
        assertEquals(fall.plusMinutes(5).toInstant(), schedule.nextBoundary(fall))
        val midnight = ZonedDateTime.parse("2027-01-02T00:00:00+08:00")
        assertEquals(midnight.toInstant(), schedule.nextBoundary(midnight.minusMinutes(1)))
    }

    @Test
    fun idleSpanContinuesAcrossEnabledPeriodsAndStartsFreshAfterUse() {
        val timer = IdlePauseTimer()
        assertEquals(15 * MINUTE_MS, timer.nextAttempt(0, 15))
        assertEquals(20 * MINUTE_MS, timer.nextAttempt(10 * MINUTE_MS, 20))
        assertFalse(timer.isDue(19 * MINUTE_MS, 20))
        assertTrue(timer.isDue(20 * MINUTE_MS, 20))
        timer.attempted(20 * MINUTE_MS)
        assertEquals(20 * MINUTE_MS + 30_000, timer.nextAttempt(20 * MINUTE_MS, 20))
        assertNull(timer.nextAttempt(20 * MINUTE_MS, null))
        assertEquals(31 * MINUTE_MS, timer.nextAttempt(21 * MINUTE_MS, 10))
    }
}
