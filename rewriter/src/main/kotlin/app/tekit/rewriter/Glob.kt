package app.tekit.rewriter

import java.util.regex.Pattern

/**
 * Compiles a host or path glob. `*` matches any run of characters, including none. A host glob's
 * `*` stops at a dot, so `*.changyan.com` covers one label and not a nested subdomain; paths keep
 * their case and let `*` cross `/`. Host globs are matched case-insensitively.
 */
internal fun glob(pattern: String, ignoreCase: Boolean = false, host: Boolean = false): Pattern {
    val wildcard = if (host) "[^.\\r\\n]*" else "[^\\r\\n]*"
    val regex = pattern.split('*').joinToString(wildcard, transform = Pattern::quote)
    val flags = if (ignoreCase) Pattern.CASE_INSENSITIVE else 0
    return Pattern.compile(regex, flags)
}
