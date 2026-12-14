package app.tekit.logs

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
        private val THREADTIME = Regex("""^\d\d-\d\d \d\d:\d\d:\d\d\.\d+\s+\d+\s+\d+ ([VDIWEF]) """)

        /** The priority of a `threadtime` line; null for buffer headers and dmesg lines. */
        fun of(line: String): LogLevel? {
            val letter = THREADTIME.find(line)?.groupValues?.get(1)?.single() ?: return null
            return ofLetter(letter)
        }

        fun ofLetter(letter: Char): LogLevel = entries.first { it.letter == letter }
    }
}

/** One line of an item file; [number] is its zero-based position in the file. */
data class LogLine(
    val number: Int,
    val text: String,
    val level: LogLevel?,
)

/**
 * Which lines of an item file are shown: one of [levels] and any of [keywords], case-insensitive.
 * An empty set places no condition.
 */
data class LogFilter(
    val levels: Set<LogLevel> = emptySet(),
    val keywords: List<String> = emptyList(),
) {
    val isActive: Boolean get() = levels.isNotEmpty() || keywords.isNotEmpty()

    fun matches(line: LogLine): Boolean =
        (levels.isEmpty() || line.level in levels) &&
            (keywords.isEmpty() || keywords.any { line.text.contains(it, ignoreCase = true) })
}

/**
 * The shown lines of an item file. [omitted] matching lines did not fit the limit; they belong
 * before `lines[omittedAt]`.
 */
data class LogText(
    val lines: List<LogLine>,
    val omitted: Int = 0,
    val omittedAt: Int = 0,
)
