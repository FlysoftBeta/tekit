package app.tekit.protocol

import kotlinx.serialization.Serializable

/** What the log collector captures and when it saves an item; pushed to teksystemd inside [DevicePolicy]. */
@Serializable
data class LogCollectConfig(
    /** Captures logcat continuously. */
    val enabled: Boolean = false,
    /** Saves an item each time capture starts. */
    val bootTrigger: Boolean = false,
    /** A logcat line containing one of these (case-insensitive) saves an item. */
    val keywords: List<String> = emptyList(),
    /** Seconds of live logcat appended to an item after its trigger; 0 saves the snapshot only. */
    val postTriggerSeconds: Int = 0,
    /** Items older than this are deleted. */
    val retentionDays: Int = 7,
)

@Serializable
enum class LogTriggerReason { BOOT, MANUAL, KEYWORD }

/** One saved item; its reasons read `BOOT`, `MANUAL` or `KEYWORD:<keyword>`. */
@Serializable
data class LogItem(
    val id: String,
    val triggeredAt: Long,
    /** Null while the append window is still open. */
    val closedAt: Long?,
    val reasons: List<String>,
    val logcatBytes: Long,
    val dmesgBytes: Long,
)

@Serializable data class LogItemList(val items: List<LogItem>)

@Serializable
enum class LogKind { LOGCAT, DMESG }

@Serializable data class LogOpenParams(val id: String, val kind: LogKind)

@Serializable data class LogIdParams(val id: String)
