package app.tekit.daemon.system

/**
 * Pure transformations for the delimiter-separated list settings. Every mutator returns the new
 * value, or `null` when the stored value would not change and no write is needed. Entries are
 * trimmed and empty entries are dropped, matching the way the settings are written.
 *
 * [wrapped] renders the value as `;a;b;` instead of `a;b`, which is the shape of
 * `Settings.Global.install_whitelist`.
 */
internal object ListCodec {
    fun values(value: String?, delimiter: Char): List<String> =
        value.orEmpty()
            .split(delimiter)
            .map(String::trim)
            .filter(String::isNotEmpty)

    fun add(current: String?, item: String, delimiter: Char, wrapped: Boolean = false): String? {
        val entry = item.trim()
        if (entry.isEmpty()) {
            return null
        }
        val values = values(current, delimiter)
        if (entry in values) {
            return null
        }
        return render(values + entry, delimiter, wrapped)
    }

    fun merge(
        current: String?,
        items: Collection<String>,
        delimiter: Char,
        wrapped: Boolean = false,
    ): String? {
        val values = values(current, delimiter)
        val missing = items.map(String::trim)
            .filter { it.isNotEmpty() && it !in values }
            .distinct()
        if (missing.isEmpty()) {
            return null
        }
        return render(values + missing, delimiter, wrapped)
    }

    fun remove(
        current: String?,
        items: Collection<String>,
        delimiter: Char,
        wrapped: Boolean = false,
    ): String? {
        if (current == null) {
            return null
        }
        val values = values(current, delimiter)
        val removed = items.map(String::trim).filter(String::isNotEmpty).toSet()
        if (removed.isEmpty()) {
            return null
        }
        val remaining = values.filter { it !in removed }
        if (remaining.size == values.size) {
            return null
        }
        return render(remaining, delimiter, wrapped)
    }

    private fun render(values: List<String>, delimiter: Char, wrapped: Boolean): String {
        val joined = values.joinToString(delimiter.toString())
        return if (wrapped && joined.isNotEmpty()) {
            "$delimiter$joined$delimiter"
        } else {
            joined
        }
    }
}
