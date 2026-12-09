package app.tekit.daemon.core.log

/** Case-insensitive substring match of logcat lines against the configured keywords. */
internal class KeywordMatcher(keywords: List<String>) {
    private val keywords = keywords.map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    /** The first keyword [line] contains, or null. */
    fun match(line: String): String? = keywords.firstOrNull { line.contains(it, ignoreCase = true) }
}

/**
 * The append window of the one open item. A further trigger while it is open extends the deadline
 * and adds its reason instead of opening a second item. Times are monotonic milliseconds.
 */
internal class ItemWindow(firstReason: String, now: Long, windowMs: Long) {
    private val reasonList = mutableListOf(firstReason)
    var deadline: Long = now + windowMs
        private set

    val reasons: List<String> get() = reasonList

    fun extend(reason: String, now: Long, windowMs: Long) {
        if (reason !in reasonList) reasonList += reason
        deadline = maxOf(deadline, now + windowMs)
    }

    fun isDue(now: Long): Boolean = now >= deadline
}

/**
 * Drops the live lines that the lookback dump already holds. The dump and the live stream read the
 * same buffer, so after the dump the stream still delivers lines up to the dump's last one.
 */
internal class DumpOverlap(private val lastDumped: String?) {
    private var pending = lastDumped != null

    /** Whether [line] is new; the first line past the dump ends the overlap. */
    fun isNew(line: String): Boolean {
        if (!pending) return true
        val last = lastDumped ?: return true
        if (line == last) {
            pending = false
            return false
        }
        val lineTime = timestamp(line)
        val lastTime = timestamp(last)
        if (lineTime == null) return false
        if (lastTime == null || lineTime > lastTime) {
            pending = false
            return true
        }
        return false
    }

    private companion object {
        /** `MM-DD HH:MM:SS.mmm`, the start of a `threadtime` line. */
        const val TIMESTAMP_LENGTH = 18

        fun timestamp(line: String): String? =
            if (line.length >= TIMESTAMP_LENGTH && line[2] == '-' && line[5] == ' ') line.substring(0, TIMESTAMP_LENGTH) else null
    }
}
