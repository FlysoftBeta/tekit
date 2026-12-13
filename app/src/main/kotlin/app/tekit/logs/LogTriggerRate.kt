package app.tekit.logs

/**
 * The minimum interval between two immediate items of the same trigger.
 *
 * With `postTriggerSeconds == 0` there is no open window to coalesce into, so a crash loop would
 * otherwise save one item and pull one dmesg per matching line. This gate allows one item per
 * trigger key in [intervalMs]; a trigger that arrives after that interval always starts a new item.
 * Only line-driven triggers use it: a manual capture is a user command and the boot trigger fires
 * once per stream. This class is pure; [LogCollector] owns one instance under its lock.
 */
internal class LogTriggerRate(
    private val intervalMs: Long = DEFAULT_INTERVAL_MS,
) {
    private val lastAllowedAt = HashMap<LogTriggerKey, Long>()

    init {
        require(intervalMs > 0) { "intervalMs must be positive" }
    }

    /**
     * Whether [key] may open an item at [now]. An allowed trigger starts a new interval; a denied
     * one changes nothing, so the next allowed trigger is still measured from the last item.
     */
    fun allow(
        key: LogTriggerKey,
        now: Long,
    ): Boolean {
        val last = lastAllowedAt[key]
        // A wall-clock rollback must not suppress a trigger until the clock catches up.
        if (last != null && now >= last && now - last < intervalMs) return false
        lastAllowedAt[key] = now
        return true
    }

    fun clear() {
        lastAllowedAt.clear()
    }

    companion object {
        /** One immediate item per trigger per five seconds: a crash loop is sampled, not copied. */
        const val DEFAULT_INTERVAL_MS = 5_000L
    }
}
