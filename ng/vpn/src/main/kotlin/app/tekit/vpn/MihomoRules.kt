package app.tekit.vpn

/**
 * Turns the rewriter's host globs into mihomo rules. A literal host is a `DOMAIN`, `*.example.com`
 * is a `DOMAIN-SUFFIX` because it covers exactly one or more labels under the domain, and every
 * other glob becomes `DOMAIN-WILDCARD`. The native merge appends `,tekit-rewriter` to each rule.
 */
object MihomoRules {
    fun render(patterns: List<String>): List<String> = patterns.map { pattern ->
        when {
            '*' !in pattern -> "DOMAIN,$pattern"
            pattern.startsWith("*.") && pattern.length > 2 && pattern.indexOf('*', startIndex = 1) == -1 ->
                "DOMAIN-SUFFIX,${pattern.substring(2)}"
            else -> "DOMAIN-WILDCARD,$pattern"
        }
    }
}
