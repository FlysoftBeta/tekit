package app.tekit.daemon.core

/**
 * Pure list transformations for Settings values. Keeping these separate makes the read-modify-write
 * rules testable without an Android device.
 */
internal object ListCodec {
    fun addDelimited(current: String?, value: String, delimiter: Char, wrapped: Boolean): String? {
        val listed = split(current, delimiter)
        if (value in listed) return null
        return join(listed + value, delimiter, wrapped)
    }

    fun removeDelimited(
        current: String,
        values: Collection<String>,
        delimiter: Char,
        wrapped: Boolean,
    ): String? {
        val listed = split(current, delimiter)
        val remaining = listed.filter { it !in values }
        if (remaining.size == listed.size) return null
        return join(remaining, delimiter, wrapped)
    }

    fun merge(current: String?, values: Collection<String>, delimiter: Char): String? {
        val listed = split(current, delimiter)
        val missing = values.filter { it !in listed }.distinct()
        if (missing.isEmpty()) return null
        return join(listed + missing, delimiter, wrapped = false)
    }

    fun split(value: String?, delimiter: Char): List<String> =
        value.orEmpty().split(delimiter).map { it.trim() }.filter { it.isNotEmpty() }

    private fun join(values: List<String>, delimiter: Char, wrapped: Boolean): String {
        if (values.isEmpty()) return ""
        val body = values.joinToString(delimiter.toString())
        return if (wrapped) "$delimiter$body$delimiter" else body
    }
}
