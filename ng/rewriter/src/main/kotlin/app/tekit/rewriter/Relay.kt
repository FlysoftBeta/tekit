package app.tekit.rewriter

import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import okio.BufferedSource
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.SequenceInputStream

/** Methods whose origin request must carry a body even when its length is zero. */
private val requiresBody = setOf("POST", "PUT", "PATCH", "PROPPATCH", "QUERY", "REPORT")

/** The URL of [target] on [destination], keeping the authority's port. */
internal fun upstreamUrl(destination: HttpUrl, target: String): HttpUrl =
    (destination.toString().removeSuffix("/") + target).toHttpUrlOrNull()
        ?: badRequest("Invalid request target")

/**
 * Converts a parsed request into the origin request. Hop-by-hop fields, `Host` and
 * `Content-Length` are left to OkHttp, which recomputes the framing of the buffered body.
 */
internal fun toUpstreamRequest(request: RewriterRequest, destination: HttpUrl): Request {
    val headers = Headers.Builder()
    for ((name, value) in request.headers.endToEnd()) {
        if (name.equals("Host", ignoreCase = true) ||
            name.equals("Content-Length", ignoreCase = true) ||
            // The 100-continue was answered locally; upstream must not wait for another one.
            name.equals("Expect", ignoreCase = true)
        ) {
            continue
        }
        headers.addUnsafeNonAscii(name, value)
    }
    if (request.body.isNotEmpty() && (request.method == "GET" || request.method == "HEAD")) {
        badRequest("${request.method} requests cannot carry a body")
    }
    val body = if (request.body.isNotEmpty() || request.method in requiresBody) {
        request.body.toRequestBody()
    } else {
        null
    }
    return Request.Builder()
        .url(upstreamUrl(destination, request.target))
        .headers(headers.build())
        .method(request.method, body)
        .build()
}

/**
 * Reads at most [limit] body bytes into [prefix]. Returns true when the body is longer than the
 * limit; the caller can then stream [prefix] plus the rest without losing data. When false the
 * whole body is in [prefix].
 */
internal fun readBounded(source: BufferedSource, prefix: Buffer, limit: Long): Boolean {
    while (prefix.size <= limit) {
        if (source.read(prefix, limit + 1 - prefix.size) == -1L) return false
        if (prefix.size > limit) return true
    }
    return true
}

/** A response body that was small enough to rewrite, plus its headers. */
internal fun Response.toOriginResponse(body: ByteArray): OriginResponse =
    OriginResponse(status = code, headers = headers.map { it.first to it.second }, body = body)

/**
 * Streams [prefix] and then [source] as one chunked body. The prefix is the part already consumed
 * while checking whether a rewrite applies.
 */
internal fun OutputStream.writeChunks(prefix: ByteArray, source: InputStream) {
    writeChunks(SequenceInputStream(ByteArrayInputStream(prefix), source))
}

internal const val REWRITE_BODY_LIMIT = HttpLimits.MAX_REWRITE_BODY_BYTES
