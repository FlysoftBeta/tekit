package app.tekit.rewriter

import app.tekit.protocol.describe
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale

/** One intercepted HTTP request whose body framing has already been removed. */
class RewriterRequest(
    val method: String,
    /** Destination host, without the port and without the user info. */
    val host: String,
    /** Path including the query string, as sent on the request line. */
    val target: String,
    val headers: List<Pair<String, String>>,
    val body: ByteArray,
)

/** A response produced locally by a route action. */
class RewriterResponse(
    val status: Int,
    val headers: List<Pair<String, String>> = emptyList(),
    val body: ByteArray = ByteArray(0),
)

/** The complete origin answer a [app.tekit.rewriter.rules.RouteAction.Rewrite] may change. */
class OriginResponse(
    val status: Int,
    val headers: List<Pair<String, String>>,
    val body: ByteArray,
)

internal typealias HeaderFields = List<Pair<String, String>>

internal class RewriterException(
    val status: Int,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

internal fun badRequest(message: String, cause: Throwable? = null): Nothing =
    throw RewriterException(400, message, cause)

internal fun gatewayFailure(cause: Throwable): Nothing =
    throw RewriterException(502, cause.describe(), cause)

/** The response the proxy itself sends for a [RewriterException]. */
internal fun RewriterException.httpResponse(): RewriterResponse =
    textResponse(status, "${reason(status)}: $message")

internal fun HeaderFields.values(name: String): List<String> =
    filter { it.first.equals(name, ignoreCase = true) }.map { it.second }

internal fun HeaderFields.connectionOptions(): Set<String> =
    values("Connection")
        .flatMap { it.split(',') }
        .map { it.trim().lowercase(Locale.ROOT) }
        .filter { it.isNotEmpty() }
        .toSet()

private val hopByHop = setOf(
    "connection",
    "keep-alive",
    "proxy-connection",
    "transfer-encoding",
    "upgrade",
    "te",
    "trailer",
    "proxy-authorization",
    "proxy-authenticate",
    "http2-settings",
)

internal fun HeaderFields.endToEnd(): HeaderFields {
    val excluded = hopByHop + connectionOptions()
    return filterNot { (name, _) -> name.startsWith(':') || name.lowercase(Locale.ROOT) in excluded }
}

internal fun HeaderFields.withoutLength(): HeaderFields =
    filterNot { it.first.equals("Content-Length", ignoreCase = true) }

private val token = Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")
private val decimal = Regex("[0-9]+")
private val hexadecimal = Regex("[0-9a-fA-F]+")
private val authority = Regex("""(?:\[[0-9a-fA-F:.]+\]|[^\[\]:/?#@\\\p{Cntrl}\s]+)(?::([0-9]+))?""")

/**
 * The origin URL for an authority (`host`, `host:port`, or `[v6]:port`). [requirePort] is set for
 * CONNECT, whose authority must name the service port.
 */
internal fun origin(scheme: String, authorityText: String, requirePort: Boolean = false): HttpUrl {
    val parsed = authority.matchEntire(authorityText) ?: badRequest("Invalid authority")
    if (requirePort && parsed.groups[1] == null) badRequest("CONNECT requires a port")
    return "$scheme://$authorityText/".toHttpUrlOrNull() ?: badRequest("Invalid authority")
}

/**
 * Bounds of one intercepted exchange. Request bodies are buffered before routing; a response is
 * streamed unless a rewrite needs it, so its bound lives with the rewrite.
 */
internal object HttpLimits {
    const val MAX_LINE_BYTES = 16 * 1024
    const val MAX_HEADER_FIELDS = 128
    const val MAX_BODY_BYTES = 64 * 1024 * 1024

    /** The largest origin answer a rewrite may buffer; larger answers stream unchanged. */
    const val MAX_REWRITE_BODY_BYTES = 4 * 1024 * 1024
}

internal class RequestHead(
    val method: String,
    val target: String,
    val headers: HeaderFields,
) {
    val close: Boolean = "close" in headers.connectionOptions()
}

/** Parses HTTP/1.1 heads and request bodies from one connection. */
internal class HttpReader(private val input: InputStream) {
    fun readHead(): RequestHead? {
        val line = readLine() ?: return null
        val parts = line.split(' ')
        if (parts.size != 3 || !token.matches(parts[0]) || parts[1].isEmpty() || parts[2] != "HTTP/1.1") {
            badRequest("Invalid request line")
        }
        return RequestHead(parts[0], parts[1], readFields())
    }

    fun readBody(headers: HeaderFields, output: OutputStream): ByteArray {
        val transferEncodings = headers.values("Transfer-Encoding")
        val lengths = headers.values("Content-Length")
        if (transferEncodings.isNotEmpty() && lengths.isNotEmpty()) {
            badRequest("Conflicting request body framing")
        }
        if (lengths.size > 1) badRequest("Multiple Content-Length headers")
        val length = lengths.firstOrNull()?.let {
            if (!decimal.matches(it)) badRequest("Invalid Content-Length")
            it.toIntOrNull()?.takeIf { value -> value <= HttpLimits.MAX_BODY_BYTES }
                ?: badRequest("Content-Length is too large")
        } ?: 0
        val chunked = transferEncodings.singleOrNull()?.equals("chunked", ignoreCase = true) == true
        if (transferEncodings.isNotEmpty() && !chunked) badRequest("Unsupported Transfer-Encoding")
        if ((chunked || length > 0) && headers.values("Expect").any { it.equals("100-continue", ignoreCase = true) }) {
            output.writeHead(100, "Continue", emptyList(), close = false)
        }

        val body = ByteArrayOutputStream()
        if (chunked) {
            readChunks(body)
        } else {
            copyBytes(length, body)
        }
        return body.toByteArray()
    }

    private fun readChunks(body: ByteArrayOutputStream) {
        while (true) {
            val size = requireLine().substringBefore(';')
            if (!hexadecimal.matches(size)) badRequest("Invalid chunk size")
            val count = size.toIntOrNull(16) ?: badRequest("Chunk size is too large")
            if (count == 0) break
            if (count > HttpLimits.MAX_BODY_BYTES - body.size()) badRequest("Chunked body is too large")
            copyBytes(count, body)
            if (input.read() != '\r'.code || input.read() != '\n'.code) badRequest("Missing chunk terminator")
        }
        readFields()
    }

    private fun copyBytes(count: Int, body: ByteArrayOutputStream) {
        if (count == 0) return
        val buffer = ByteArray(minOf(count, 8192))
        var remaining = count
        while (remaining > 0) {
            val read = input.read(buffer, 0, minOf(remaining, buffer.size))
            if (read < 0) badRequest("Incomplete request body")
            body.write(buffer, 0, read)
            remaining -= read
        }
    }

    private fun readFields(): HeaderFields = buildList {
        while (true) {
            val line = requireLine()
            if (line.isEmpty()) break
            if (size >= HttpLimits.MAX_HEADER_FIELDS) badRequest("Too many header fields")
            val name = line.substringBefore(':')
            if (name.length == line.length || !token.matches(name)) badRequest("Invalid header field name")
            val value = line.substring(name.length + 1).trim(' ', '\t')
            if (value.any { it.code in 0..31 && it != '\t' || it.code == 127 }) {
                badRequest("Invalid header field value")
            }
            add(name to value)
        }
    }

    private fun requireLine(): String = readLine() ?: badRequest("Unexpected EOF")

    private fun readLine(): String? {
        val bytes = ByteArrayOutputStream()
        while (true) {
            when (val byte = input.read()) {
                -1 -> if (bytes.size() == 0) return null else badRequest("Incomplete HTTP line")
                '\r'.code -> {
                    if (input.read() != '\n'.code) badRequest("Missing line feed")
                    // ByteArrayOutputStream.toString(Charset) is a Java 10 API absent on Android 9.
                    return String(bytes.toByteArray(), Charsets.ISO_8859_1)
                }
                '\n'.code -> badRequest("Missing carriage return")
                else -> {
                    if (bytes.size() >= HttpLimits.MAX_LINE_BYTES) badRequest("HTTP line is too long")
                    bytes.write(byte)
                }
            }
        }
    }
}

private fun carriesResponseLength(status: Int): Boolean = status !in 100..199 && status != 204

internal fun hasResponseBody(method: String, status: Int): Boolean =
    method != "HEAD" && carriesResponseLength(status) && status != 304

internal fun OutputStream.writeResponse(response: RewriterResponse, method: String, close: Boolean) {
    val status = response.status
    val headers = response.headers.endToEnd().withoutLength()
    val framed = if (carriesResponseLength(status) && status != 304) {
        headers + ("Content-Length" to response.body.size.toString())
    } else {
        headers
    }
    writeHead(status, reason(status), framed, close)
    if (hasResponseBody(method, status)) write(response.body)
    flush()
}

internal fun OutputStream.writeHead(status: Int, reason: String, headers: HeaderFields, close: Boolean) {
    val head = buildString {
        append("HTTP/1.1 $status $reason\r\n")
        for ((name, value) in headers) {
            append("$name: $value\r\n")
        }
        if (close) append("Connection: close\r\n")
        append("\r\n")
    }
    write(head.toByteArray(Charsets.ISO_8859_1))
    flush()
}

internal fun OutputStream.writeChunks(input: InputStream) {
    val buffer = ByteArray(8192)
    while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        writeChunk(buffer, 0, read)
    }
    write("0\r\n\r\n".toByteArray())
    flush()
}

private fun OutputStream.writeChunk(bytes: ByteArray, offset: Int, count: Int) {
    write("${count.toString(16)}\r\n".toByteArray())
    write(bytes, offset, count)
    write("\r\n".toByteArray())
    flush()
}

internal fun textResponse(
    status: Int,
    body: String,
    contentType: String = "text/plain; charset=utf-8",
): RewriterResponse = RewriterResponse(status, listOf("Content-Type" to contentType), body.toByteArray())

internal fun reason(status: Int): String = when (status) {
    100 -> "Continue"
    200 -> "OK"
    201 -> "Created"
    204 -> "No Content"
    207 -> "Multi-Status"
    301 -> "Moved Permanently"
    302 -> "Found"
    304 -> "Not Modified"
    400 -> "Bad Request"
    403 -> "Forbidden"
    404 -> "Not Found"
    405 -> "Method Not Allowed"
    408 -> "Request Timeout"
    421 -> "Misdirected Request"
    500 -> "Internal Server Error"
    502 -> "Bad Gateway"
    503 -> "Service Unavailable"
    else -> ""
}
