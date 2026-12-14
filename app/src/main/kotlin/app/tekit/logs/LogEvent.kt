package app.tekit.logs

import kotlinx.serialization.Serializable

/** Why an event was recorded. */
enum class LogReason {
    BOOT,
    MANUAL,
    KEYWORD,
    PRESET,
}

/** Where a record sits in its source's timeline: the block's order, then the line in that block. */
@Serializable
data class LogPosition(
    val block: Long,
    val line: Int,
) : Comparable<LogPosition> {
    override fun compareTo(other: LogPosition): Int =
        compareValuesBy(this, other, LogPosition::block, LogPosition::line)
}

/** One moment an event was triggered at; [position] is the logcat line that was the newest then. */
@Serializable
data class LogNode(
    val time: Long,
    val position: LogPosition,
)

/**
 * One event on the log stream: a range of logcat positions and the nodes that triggered it.
 *
 * An event owns no log text, so overlapping events share the lines they cover. [trigger] is the
 * matched keyword or preset name, null for [LogReason.BOOT] and [LogReason.MANUAL]. [color] is an
 * index below [LogEventColors.COUNT] and never changes. [open] is true while the event still
 * records the lines after its last node.
 */
@Serializable
data class LogEvent(
    val id: Long,
    val reason: LogReason,
    val trigger: String?,
    val color: Int,
    val start: LogPosition,
    val end: LogPosition,
    val nodes: List<LogNode>,
    val open: Boolean,
)

/** Picks the palette index of a new event. */
object LogEventColors {
    const val COUNT = 8

    /**
     * The next color after the newest event's that no event overlapping [start] and not the newest
     * event uses. With every color taken, only the newest event's color is avoided.
     */
    fun next(
        events: List<LogEvent>,
        start: LogPosition,
    ): Int {
        val newest = events.maxByOrNull { it.id } ?: return 0
        val taken = events.filter { it.end >= start }.mapTo(mutableSetOf(newest.color)) { it.color }
        val candidates = (1 until COUNT).map { (newest.color + it) % COUNT }
        return candidates.firstOrNull { it !in taken } ?: candidates.first()
    }
}
