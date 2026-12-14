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
 * so one line never triggers twice.
 */
internal class KeywordMatcher(
    keywords: List<String>,
    presets: List<String> = emptyList(),
) {
    /** The reason of the event and, for KEYWORD/PRESET, the matched value. */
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
