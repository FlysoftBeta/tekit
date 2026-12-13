package app.tekit.rewriter.rules

import app.tekit.rewriter.LocalAdmin
import app.tekit.rewriter.OriginResponse
import app.tekit.rewriter.RewriterRequest
import app.tekit.rewriter.RewriterResponse
import app.tekit.rewriter.glob
import java.util.Locale
import java.util.regex.Pattern

/** What to do with an intercepted HTTP request. */
sealed interface RouteAction {
    /** Answers locally without touching the network. */
    data class Mock(val status: Int, val contentType: String, val body: ByteArray) : RouteAction

    /** Answers 403 with a plain-text body. */
    data object Reject : RouteAction

    /** Forwards to the real origin and streams the answer back. */
    data object Passthrough : RouteAction

    /**
     * Custom logic in code. Returning null means passthrough. [name] appears in logs and errors.
     */
    class Handler(
        val name: String,
        val handle: (RewriterRequest) -> RewriterResponse?,
    ) : RouteAction

    /**
     * Forwards to the origin, buffers its answer when it fits the rewrite limit and lets [rewrite]
     * replace it. Returning null keeps the origin answer unchanged. An answer the rewrite cannot
     * understand throws [UnexpectedOriginResponse], which the server logs before passing the origin
     * answer through unchanged. [name] appears in logs.
     */
    class Rewrite(
        val name: String,
        val rewrite: (RewriterRequest, OriginResponse) -> RewriterResponse?,
    ) : RouteAction
}

/** The origin answered in a shape a [RouteAction.Rewrite] does not understand. */
class UnexpectedOriginResponse(message: String, cause: Throwable? = null) : Exception(message, cause)

/** A route whose [enabled] is false (read per request) does not match. */
data class Route(
    val host: String,
    val path: String,
    val action: RouteAction,
    val enabled: () -> Boolean = { true },
)

/**
 * First enabled matching route wins; no match means [RouteAction.Passthrough]. Host globs are
 * case-insensitive, path globs are not, and the query string is ignored for matching.
 *
 * [localAdmin] is the window the local-admin routes read; the server exposes the same object so one
 * activation switches both the check-code and send-message endpoints.
 */
class RuleTable(
    routes: List<Route>,
    val localAdmin: LocalAdmin = LocalAdmin(),
) {
    val routes: List<Route> = routes.toList()

    private class CompiledRoute(val route: Route) {
        val host: Pattern = glob(route.host, ignoreCase = true, host = true)
        val path: Pattern = glob(route.path)
    }

    private val compiled = this.routes.map(::CompiledRoute)

    fun match(host: String, path: String): RouteAction {
        val pathname = path.substringBefore('?')
        return compiled.firstOrNull {
            it.host.matcher(host).matches() &&
                it.path.matcher(pathname).matches() &&
                it.route.enabled()
        }?.route?.action ?: RouteAction.Passthrough
    }

    /** Distinct host patterns the VPN core must divert to the rewriter. */
    val hostPatterns: List<String>
        get() = routes.map { it.host.lowercase(Locale.ROOT) }.distinct()
}
