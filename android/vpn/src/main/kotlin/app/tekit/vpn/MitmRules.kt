package app.tekit.vpn

object MitmRules {
    fun render(patterns: List<String>): List<String> = patterns.map { pattern ->
        when {
            '*' !in pattern -> "DOMAIN,$pattern"
            pattern.startsWith("*.") && pattern.length > 2 && pattern.indexOf('*', startIndex = 1) == -1 ->
                "DOMAIN-SUFFIX,${pattern.substring(2)}"
            else -> "DOMAIN-WILDCARD,$pattern"
        }
    }
}
