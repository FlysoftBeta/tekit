package app.tekit.logs

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.serialization.Serializable

/** The logcat priorities, lowest first; [letter] is their `threadtime` column. */
enum class LogLevel(val letter: Char) {
    VERBOSE('V'),
    DEBUG('D'),
    INFO('I'),
    WARN('W'),
    ERROR('E'),
    FATAL('F'),
    ;

    companion object {
        fun ofLetter(letter: Char): LogLevel = entries.first { it.letter == letter }
    }
}

/**
 * Which lines are shown: those of [sources] with one of [levels] and any of [keywords],
 * case-insensitive. Empty levels and keywords place no condition. With both sources the kernel
 * lines are interleaved by their wall-clock time.
 */
@Serializable
data class LogFilter(
    val sources: Set<LogSource> = LogSource.entries.toSet(),
    val levels: Set<LogLevel> = emptySet(),
    val keywords: List<String> = emptyList(),
) {
    val isActive: Boolean
        get() = sources.size != LogSource.entries.size || levels.isNotEmpty() || keywords.isNotEmpty()

    fun matches(
        source: LogSource,
        record: LogRecord,
    ): Boolean =
        source in sources &&
            (levels.isEmpty() || record.level in levels) &&
            (keywords.isEmpty() || keywords.any { record.text.contains(it, ignoreCase = true) })
}

/** Renders records the way they are shown and handed to other apps. */
internal class LogFormat(zone: ZoneId = ZoneId.systemDefault()) {
    private val time = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss.SSS").withZone(zone)

    /**
     * A logcat line as it is; a kernel line with its wall-clock time in the `threadtime` columns and
     * `kernel` in place of the process, preceded by `~` when the time is approximate.
     */
    fun line(
        source: LogSource,
        record: LogRecord,
    ): String {
        if (source == LogSource.LOGCAT) return record.text
        val origin = (if (record.approximate) "~kernel" else "kernel").padStart(ORIGIN_WIDTH)
        val level = record.level?.letter ?: ' '
        return "${time.format(Instant.ofEpochMilli(record.time))} $origin $level ${record.text}"
    }

    private companion object {
        const val ORIGIN_WIDTH = 11
    }
}
