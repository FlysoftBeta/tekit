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

    /** Custom logic in code. Returning null means passthrough. [name] appears in logs. */
    class Handler(val name: String, val handle: (MitmRequest) -> MitmResponse?) : RouteAction

    /**
     * Forwards to the origin, buffers its answer and lets [rewrite] replace it. Returning null
     * keeps the origin answer unchanged because nothing applies to it; an origin answer the rewrite
     * cannot understand is an [UnexpectedOriginResponse], which is logged before the answer passes
     * through unchanged. [name] appears in logs.
     */
    class Rewrite(
        val name: String,
        val rewrite: (MitmRequest, OriginResponse) -> MitmResponse?,
    ) : RouteAction
}

/** The origin answered in a shape a [RouteAction.Rewrite] does not understand. */
class UnexpectedOriginResponse(message: String, cause: Throwable? = null) : Exception(message, cause)

/** One complete origin response, available to a [RouteAction.Rewrite]. */
class OriginResponse(
    val status: Int,
    val headers: List<Pair<String, String>>,
    val body: ByteArray,
)

/** A route whose [enabled] is false (read per request) does not match. */
data class Route(
    val host: String,
    val path: String,
    val action: RouteAction,
    val enabled: () -> Boolean = { true },
)

class MitmRequest(
    val scheme: String,
    val method: String,
    val host: String,
    /** Path including the query string, as sent on the request line. */
    val target: String,
    val headers: List<Pair<String, String>>,
    val body: ByteArray,
)

/** A locally produced response. */
class MitmResponse(
    val status: Int,
    val headers: List<Pair<String, String>>,
    val body: ByteArray,
)

/** First enabled matching route wins; no match means [RouteAction.Passthrough]. */
class RouteTable(val routes: List<Route>) {
    private class CompiledRoute(val route: Route) {
        val host = glob(route.host, ignoreCase = true)
        val path = glob(route.path)
    }

    private val compiled = routes.map(::CompiledRoute)

    fun match(host: String, path: String): RouteAction {
        val hostname = foldHost(host)
        val pathname = path.substringBefore('?')
        return compiled.firstOrNull {
            it.host.matcher(hostname).matches() && it.path.matcher(pathname).matches() && it.route.enabled()
        }?.route?.action ?: RouteAction.Passthrough
    }

    /** Distinct host patterns the VPN core must divert to the MITM server. */
    val hostPatterns: List<String>
        get() = routes.map { it.host.lowercase() }.distinct()
}

/** Where one certificate (chain + PKCS#8 key in one PEM) comes from. */
sealed interface CertSource {
    /** PEM packaged as a classpath resource, e.g. `certs/default.pem`. */
    data class Resource(val path: String) : CertSource

    /** PEM supplied at runtime, e.g. by the server configuration. */
    data class Pem(val pem: String) : CertSource
}

/** A certificate served for the hosts matching [hostPattern]. */
data class CertEntry(val hostPattern: String, val source: CertSource)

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
