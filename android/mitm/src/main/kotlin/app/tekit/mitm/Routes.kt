package app.tekit.mitm

import java.util.Locale
import java.util.regex.Pattern

/**
 * What to do with an intercepted HTTP request. Host and path patterns are globs where `*` matches
 * any run of characters (hosts case-insensitively), as in the reference proxy.
 */
sealed interface RouteAction {
    /** Answers locally without touching the network. */
    data class Mock(val status: Int, val contentType: String, val body: String) : RouteAction

    /** 403 with a plain-text body. */
    data object Reject : RouteAction

    /** Forwards to the real origin and streams the answer back. */
    data object Passthrough : RouteAction

    /** Custom logic in code. [name] appears in logs. */
    class Handler(val name: String, val handle: (MitmRequest) -> MitmResponse) : RouteAction
}

data class Route(val host: String, val path: String, val action: RouteAction)

class MitmRequest(
    val scheme: String,
    val method: String,
    val host: String,
    /** Path including the query string, as sent on the request line. */
    val target: String,
    val headers: List<Pair<String, String>>,
    val body: ByteArray,
)

class MitmResponse(val status: Int, val headers: List<Pair<String, String>>, val body: ByteArray)

/** First matching route wins; no match means [RouteAction.Passthrough]. */
class RouteTable(val routes: List<Route>) {
    private class CompiledRoute(val route: Route) {
        val host = glob(route.host, ignoreCase = true)
        val path = glob(route.path)
    }

    private val compiled = routes.map(::CompiledRoute)

    fun match(host: String, path: String): RouteAction {
        val hostname = foldHost(host)
        val pathname = path.substringBefore('?')
        return compiled.firstOrNull { it.host.matcher(hostname).matches() && it.path.matcher(pathname).matches() }
            ?.route?.action ?: RouteAction.Passthrough
    }

    /** Distinct host patterns the VPN core must divert to the MITM server. */
    val hostPatterns: List<String>
        get() = routes.map { it.host.lowercase() }.distinct()
}

/** One certificate (chain + PKCS#8 key in one PEM classpath resource) per host pattern. */
data class CertEntry(val hostPattern: String, val pemResource: String)

internal fun glob(pattern: String, ignoreCase: Boolean = false): Pattern {
    val literal = if (ignoreCase) foldHost(pattern) else pattern
    return Pattern.compile(literal.split('*').joinToString("[^\\n\\r\\u2028\\u2029]*", transform = Pattern::quote))
}

internal fun foldHost(host: String): String = buildString(host.length) {
    // JavaScript's non-Unicode ignoreCase only folds single code units and preserves non-ASCII.
    for (char in host) {
        if (char.code < 128) {
            append(char.uppercaseChar())
        } else {
            val upper = char.toString().uppercase(Locale.ROOT)
            append(upper.singleOrNull()?.takeIf { it.code >= 128 } ?: char)
        }
    }
}
