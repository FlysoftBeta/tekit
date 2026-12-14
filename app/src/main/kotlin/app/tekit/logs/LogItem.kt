package app.tekit.logs

import kotlinx.serialization.Serializable

/** Why an item was saved. */
enum class LogReason {
    BOOT,
    MANUAL,
    KEYWORD,
    PRESET,
}

/** The two files an item owns; the UI reads them through [LogStore]. */
enum class LogKind {
    LOGCAT,
    DMESG,
}

/**
 * One saved capture.
 *
 * [trigger] is the matched keyword or preset name, null for [LogReason.BOOT] and
 * [LogReason.MANUAL]. [keywords] is the configured keyword list when the item was triggered and
 * [preset] the preset name of a [LogReason.PRESET] item. [closedAt] stays null while the
 * post-trigger window is open. [triggerLine] is the zero-based `logcat.txt` line the capture was
 * triggered at, null in a record that does not carry it.
 */
@Serializable
data class LogItem(
    val id: String,
    val reason: LogReason,
    val trigger: String?,
    val startedAt: Long,
    val closedAt: Long?,
    val keywords: List<String>,
    val preset: String?,
    val triggerLine: Int? = null,
)
