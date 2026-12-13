package app.tekit.logs

/**
 * The built-in triggers. The configuration stores their names in [app.tekit.state.LogCollectConfig.presets];
 * each one matches the system log lines it names.
 */
enum class LogPreset {
    FORCE_STOP,
    CRASH,
    APP_START,
    PACKAGE_CHANGE,
    ;

    internal fun matches(line: String): Boolean = PATTERNS.getValue(this).any { it.containsMatchIn(line) }

    companion object {
        /** The preset of [name], or null for a name this build does not know. */
        fun fromName(name: String): LogPreset? = entries.firstOrNull { it.name == name }

        /**
         * The system log lines each preset matches, as ActivityManager, PackageManager, the runtime
         * and libc write them (`threadtime` format, so the tag precedes the message).
         */
        private val PATTERNS: Map<LogPreset, List<Regex>> = mapOf(
            // `am force-stop` and the settings button; uninstall stops carry other reasons.
            FORCE_STOP to listOf(
                Regex("""ActivityManager\s*: Force stopping \S+ .*: from pid \d+"""),
            ),
            CRASH to listOf(
                Regex("""AndroidRuntime\s*: FATAL EXCEPTION:"""),
                Regex("""libc\s*: Fatal signal \d+"""),
            ),
            // A process start for an activity, service, broadcast or provider: launches and wake-ups alike.
            APP_START to listOf(
                Regex("""ActivityManager\s*: Start proc \d+:"""),
            ),
            PACKAGE_CHANGE to listOf(
                Regex("""PackageManager\s*: installation completed for package:"""),
                Regex("""PackageManager\s*: Update package \S+ code path from"""),
                Regex("""ActivityManager\s*: Force stopping \S+ .*: (pkg removed|deletePackageX|replace pkg)$"""),
            ),
        )
    }
}

/**
 * Matches logcat lines against the configured keywords (case-insensitive substrings) and the
 * enabled presets. The first keyword wins over every preset, and a line yields at most one match,
 * so one line can never open more than one item.
 */
internal class KeywordMatcher(
    keywords: List<String>,
    presets: List<String> = emptyList(),
) {
    /** The reason an item gets and, for KEYWORD/PRESET, the matched value. */
    data class Match(
        val reason: LogReason,
        val trigger: String?,
    )

    private val keywords = keywords.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    private val presets = presets.mapNotNull { LogPreset.fromName(it) }.distinct()

    fun match(line: String): Match? {
        keywords.firstOrNull { line.contains(it, ignoreCase = true) }?.let { keyword ->
            return Match(LogReason.KEYWORD, keyword)
        }
        return presets.firstOrNull { it.matches(line) }?.let { preset ->
            Match(LogReason.PRESET, preset.name)
        }
    }
}

/**
 * The bounded lookback of the continuous stream: the last [maxLines] lines, and never more than
 * [maxBytes] of UTF-8 text. A trigger copies [snapshot] into its item, so every item starts with
 * the lines that led to it.
 */
internal class LogRing(
    private val maxLines: Int = MAX_LINES,
    private val maxBytes: Int = MAX_BYTES,
) {
    private val lines = ArrayDeque<String>()
    private var bytes = 0

    init {
        require(maxLines > 0) { "maxLines must be positive" }
        require(maxBytes > 0) { "maxBytes must be positive" }
    }

    val size: Int get() = lines.size

    fun add(line: String) {
        lines.addLast(line)
        bytes += byteSize(line)
        while (lines.size > maxLines || (bytes > maxBytes && lines.size > 1)) {
            bytes -= byteSize(lines.removeFirst())
        }
    }

    fun snapshot(): List<String> = lines.toList()

    fun clear() {
        lines.clear()
        bytes = 0
    }

    private fun byteSize(line: String): Int = line.toByteArray(Charsets.UTF_8).size + 1

    companion object {
        const val MAX_LINES = 200
        const val MAX_BYTES = 256 * 1024
    }
}
