package app.tekit.focus

import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZonedDateTime

internal const val DAY_MINUTES = 24 * 60
internal const val DEFAULT_IDLE_MINUTES = 15
internal val IDLE_MINUTES = 10..20

@Serializable
internal data class UsagePeriod(
    val start: Int,
    val name: String = "",
    val autoPause: Boolean = false,
    val idleMinutes: Int = DEFAULT_IDLE_MINUTES,
    val requireFocus: Boolean = true,
)

/** Each boundary starts a period that lasts until the next boundary or midnight. */
@Serializable
internal data class UsageSchedule(val periods: List<UsagePeriod> = defaultPeriods) {
    init {
        require(periods.firstOrNull()?.start == 0)
        require(periods.all { it.start in 0 until DAY_MINUTES && it.idleMinutes in IDLE_MINUTES })
        require(periods.zipWithNext().all { (first, second) -> first.start < second.start })
    }

    fun at(now: ZonedDateTime): UsagePeriod = periods.last { it.start <= now.hour * 60 + now.minute }

    fun nextBoundary(now: ZonedDateTime): Instant {
        val instant = now.toInstant()
        val rules = now.zone.rules
        val midnight = now.toLocalDate().atStartOfDay()
        val nextCut = periods.asSequence().drop(1).map { midnight.plusMinutes(it.start.toLong()) }
            .plus(midnight.plusDays(1))
            .flatMap { local: LocalDateTime -> rules.getValidOffsets(local).asSequence().map(local::toInstant) }
            .filter { it > instant }
            .minOrNull()
        return listOfNotNull(nextCut, rules.nextTransition(instant)?.instant).minOrNull()
            ?: midnight.plusDays(1).atZone(now.zone).toInstant()
    }

    fun split(start: Int): UsageSchedule {
        if (start !in 1 until DAY_MINUTES || periods.any { it.start == start }) return this
        val before = periods.last { it.start < start }
        return UsageSchedule((periods + before.copy(start = start, name = "")).sortedBy { it.start })
    }

    fun edit(start: Int, period: UsagePeriod): UsageSchedule {
        val index = periods.indexOfFirst { it.start == start }
        if (index < 0 || period.idleMinutes !in IDLE_MINUTES) return this
        val min = periods.getOrNull(index - 1)?.start?.plus(1) ?: 0
        val max = if (index == 0) 0 else (periods.getOrNull(index + 1)?.start ?: DAY_MINUTES) - 1
        if (period.start !in min..max) return this
        return UsageSchedule(periods.map { if (it.start == start) period else it })
    }

    fun merge(start: Int): UsageSchedule =
        if (start == 0) this else UsageSchedule(periods.filterNot { it.start == start })

    companion object {
        private val defaultPeriods = listOf(
            UsagePeriod(0, autoPause = true, requireFocus = false),
            UsagePeriod(7 * 60 + 20),
            UsagePeriod(12 * 60, autoPause = true, requireFocus = false),
            UsagePeriod(14 * 60 + 30),
            UsagePeriod(17 * 60 + 30, autoPause = true, requireFocus = false),
            UsagePeriod(18 * 60 + 30),
            UsagePeriod(21 * 60 + 30, autoPause = true, requireFocus = false),
        )
    }
}
