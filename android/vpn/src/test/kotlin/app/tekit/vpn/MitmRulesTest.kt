package app.tekit.vpn

import org.junit.Assert.assertEquals
import org.junit.Test

class MitmRulesTest {
    @Test
    fun rendersLiteralSuffixAndWildcardPatternsInOrder() {
        assertEquals(
            listOf(
                "DOMAIN-SUFFIX,a.com",
                "DOMAIN,example.com",
                "DOMAIN-WILDCARD,api*.example.com",
                "DOMAIN-WILDCARD,*.*.example.com",
                "DOMAIN-WILDCARD,*",
                "DOMAIN-WILDCARD,*.",
            ),
            MitmRules.render(listOf("*.a.com", "example.com", "api*.example.com", "*.*.example.com", "*", "*.")),
        )
    }

    @Test
    fun rendersAnEmptyList() {
        assertEquals(emptyList<String>(), MitmRules.render(emptyList()))
    }
}
