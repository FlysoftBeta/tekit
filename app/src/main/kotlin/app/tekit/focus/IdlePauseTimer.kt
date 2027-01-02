package app.tekit.focus

/** An idle span can cross adjacent periods that both enable auto-pause. */
internal class IdlePauseTimer {
    private var idleSince: Long? = null
    private var retryAt = 0L

    fun nextAttempt(now: Long, idleMinutes: Int?): Long? =
        updateDeadline(now, idleMinutes)?.let { maxOf(it, retryAt) }

    fun isDue(now: Long, idleMinutes: Int?): Boolean =
        updateDeadline(now, idleMinutes)?.let { now >= it } == true

    fun attempted(now: Long) {
        retryAt = now + 30_000
    }

    private fun updateDeadline(now: Long, idleMinutes: Int?): Long? {
        if (idleMinutes == null) {
            idleSince = null
            retryAt = 0L
            return null
        }
        val since = idleSince ?: now.also { idleSince = it }
        return since + idleMinutes * MINUTE_MS
    }
}
