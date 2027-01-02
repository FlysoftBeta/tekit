package app.tekit.focus

internal data class FocusUsageBucket(val outsideFocus: Long, val byIntent: Map<FocusIntent, Long>) {
    val total: Long get() = outsideFocus + byIntent.values.sum()
}

/** Attributes observed foreground use to the session covering it, within each chart interval. */
internal fun focusUsageBuckets(
    boundaries: List<Long>,
    until: Long,
    usage: List<AppUse>,
    sessions: List<FocusSession>,
): List<FocusUsageBucket> {
    val orderedSessions = sessions.sortedBy { it.start }
    return boundaries.zipWithNext().map { (start, boundaryEnd) ->
        val end = minOf(boundaryEnd, until)
        val focus = orderedSessions.filter { overlap(it.start, it.end, start, end) > 0 }
        val byIntent = mutableMapOf<FocusIntent, Long>()
        var outsideFocus = 0L
        for (use in usage) {
            val left = maxOf(start, use.start)
            val right = minOf(end, use.end)
            if (left >= right) continue
            var cursor = left
            for (session in focus) {
                if (session.start >= right) break
                val focusStart = maxOf(cursor, session.start)
                val focusEnd = minOf(right, session.end)
                if (focusStart >= focusEnd) continue
                outsideFocus += focusStart - cursor
                byIntent.merge(session.intent, focusEnd - focusStart, Long::plus)
                cursor = focusEnd
            }
            outsideFocus += right - cursor
        }
        FocusUsageBucket(outsideFocus, byIntent)
    }
}
