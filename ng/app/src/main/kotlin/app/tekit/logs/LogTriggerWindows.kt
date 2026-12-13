package app.tekit.logs

/** The identity of one trigger window: a reason and, for keyword/preset triggers, its value. */
internal data class LogTriggerKey(
    val reason: LogReason,
    val trigger: String?,
)

/**
 * The trigger windows that currently have an open item.
 *
 * A second trigger with the same key inside the configured window extends that item instead of
 * opening another one, so a noisy tag produces one item per burst rather than one per line. This
 * class is pure; [LogCollector] owns one instance under its lock.
 */
internal class LogTriggerWindows {
    private val open = LinkedHashMap<String, LogTriggerKey>()

    val size: Int get() = open.size

    /** True when [key] already has an open item. */
    fun isOpen(key: LogTriggerKey): Boolean = key in open.values

    /** Registers [itemId] for [key]; returns false without registering when [key] is open. */
    fun register(
        key: LogTriggerKey,
        itemId: String,
    ): Boolean {
        if (isOpen(key)) return false
        open[itemId] = key
        return true
    }

    /** Forgets the window of [itemId], which just closed. */
    fun close(itemId: String) {
        open.remove(itemId)
    }

    fun clear() {
        open.clear()
    }
}
