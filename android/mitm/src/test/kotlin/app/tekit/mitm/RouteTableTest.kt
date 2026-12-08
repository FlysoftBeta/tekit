package app.tekit.mitm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class RouteTableTest {
    @Test
    fun firstMatchWinsAndIgnoresTheQuery() {
        val mock = RouteAction.Mock(200, "text/plain", "first")
        val table = RouteTable(
            listOf(
                Route("*.Example.com", "/ok", mock),
                Route("foo.example.com", "/*", RouteAction.Reject),
                Route("FOO.EXAMPLE.COM", "/unused", RouteAction.Reject),
            ),
        )

        assertSame(mock, table.match("FOO.EXAMPLE.COM", "/ok?ignored=/other"))
        assertSame(mock, table.match("foo.bar.example.com", "/ok"))
        assertSame(RouteAction.Reject, table.match("foo.example.com", "/OK"))
        assertSame(RouteAction.Passthrough, table.match("example.com", "/ok"))
        assertSame(RouteAction.Passthrough, table.match("foo.bar.example.com", "/OK"))
        assertEquals(listOf("*.example.com", "foo.example.com"), table.hostPatterns)
    }

    @Test
    fun disabledRoutesDoNotMatch() {
        var enabled = false
        val mock = RouteAction.Mock(200, "text/plain", "switched")
        val table = RouteTable(
            listOf(
                Route("example.com", "/x", mock) { enabled },
                Route("example.com", "/*", RouteAction.Reject),
            ),
        )

        assertSame(RouteAction.Reject, table.match("example.com", "/x"))
        enabled = true
        assertSame(mock, table.match("example.com", "/x"))
    }

    @Test
    fun starCanBeEmptyAndRegexMetacharactersAreLiteral() {
        val table = RouteTable(listOf(Route("a**b.test", "/[x]+.*(ends)$", RouteAction.Reject)))

        assertSame(RouteAction.Reject, table.match("ab.test", "/[x]+.(ends)$"))
        assertSame(RouteAction.Reject, table.match("a.b.b.test", "/[x]+.more/segments(ends)$?x=y"))
        assertSame(RouteAction.Passthrough, table.match("abXtest", "/[x]+.(ends)$"))
        assertSame(RouteAction.Passthrough, table.match("ab.test", "/xxx.(ends)$"))
        assertSame(RouteAction.Passthrough, table.match("ab.test", "/[x]+.\n(ends)$"))
        assertSame(RouteAction.Passthrough, table.match("ab.test", "/[x]+.(ends)\$extra"))
    }

    @Test
    fun hostCaseFoldingMatchesJavaScriptGlob() {
        val table = RouteTable(listOf(Route("Ék.example", "*", RouteAction.Reject)))

        assertSame(RouteAction.Reject, table.match("éK.example", ""))
        assertSame(RouteAction.Passthrough, table.match("éK.example", "/"))
    }
}
