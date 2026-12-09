package app.tekit.daemon.core.log

import app.tekit.protocol.LogKeywordPreset
import app.tekit.protocol.LogTriggerReason

/**
 * Matches logcat lines against the configured keywords (case-insensitive substrings) and the
 * enabled presets; the result is the item reason, `KEYWORD:<keyword>` or `PRESET:<preset>`.
 */
internal class KeywordMatcher(keywords: List<String>, presets: List<LogKeywordPreset> = emptyList()) {
    private val keywords = keywords.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    private val presets = presets.distinct()

    /** The reason of the first keyword or preset [line] matches, or null. */
    fun match(line: String): String? {
        keywords.firstOrNull { line.contains(it, ignoreCase = true) }?.let {
            return "${LogTriggerReason.KEYWORD.name}:$it"
        }
        return presets.firstOrNull { preset -> PRESET_PATTERNS.getValue(preset).any { it.containsMatchIn(line) } }
            ?.let { "${LogTriggerReason.PRESET.name}:${it.name}" }
    }

    companion object {
        /**
         * The system log lines each preset matches, as ActivityManager, PackageManager, the
         * runtime and libc write them (`threadtime` format, so the tag precedes the message).
         */
        val PRESET_PATTERNS: Map<LogKeywordPreset, List<Regex>> = mapOf(
            // `am force-stop` and the settings button; uninstall stops carry other reasons.
            LogKeywordPreset.FORCE_STOP to listOf(Regex("""ActivityManager\s*: Force stopping \S+ .*: from pid \d+""")),
            LogKeywordPreset.CRASH to listOf(
                Regex("""AndroidRuntime\s*: FATAL EXCEPTION:"""),
                Regex("""libc\s*: Fatal signal \d+"""),
            ),
            // A process start for an activity, service, broadcast or provider: launches and wake-ups alike.
            LogKeywordPreset.APP_START to listOf(Regex("""ActivityManager\s*: Start proc \d+:""")),
            LogKeywordPreset.PACKAGE_CHANGE to listOf(
                Regex("""PackageManager\s*: installation completed for package:"""),
                Regex("""PackageManager\s*: Update package \S+ code path from"""),
                Regex("""ActivityManager\s*: Force stopping \S+ .*: (pkg removed|deletePackageX|replace pkg)$"""),
            ),
        )
    }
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
