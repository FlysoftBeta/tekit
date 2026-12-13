package app.tekit.vpn

import org.junit.Assert.assertEquals
import org.junit.Test

class MihomoRulesTest {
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
            MihomoRules.render(
                listOf("*.a.com", "example.com", "api*.example.com", "*.*.example.com", "*", "*."),
            ),
        )
    }

    @Test
    fun rendersAnEmptyList() {
        assertEquals(emptyList<String>(), MihomoRules.render(emptyList()))
    }
}
