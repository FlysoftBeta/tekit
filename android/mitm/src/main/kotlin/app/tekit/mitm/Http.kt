package app.tekit.mitm

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale

internal typealias HeaderFields = List<Pair<String, String>>

internal class RequestHead(val method: String, val target: String, val headers: HeaderFields) {
    val close = "close" in headers.connectionOptions()
}

internal fun HeaderFields.values(name: String): List<String> =
    filter { it.first.equals(name, ignoreCase = true) }.map { it.second }

private fun HeaderFields.connectionOptions(): Set<String> =
    values("Connection").flatMap { it.split(',') }.map { it.trim().lowercase(Locale.ROOT) }.toSet()

private val hopByHop = setOf(
    "connection", "keep-alive", "proxy-connection", "transfer-encoding", "upgrade", "te", "trailer",
    "proxy-authorization", "proxy-authenticate", "http2-settings",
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

internal fun origin(scheme: String, host: String, requirePort: Boolean = false): HttpUrl {
    val parsed = authority.matchEntire(host) ?: badRequest("Invalid authority")
    if (requirePort && parsed.groups[1] == null) badRequest("CONNECT requires a port")
    return "$scheme://$host/".toHttpUrlOrNull() ?: badRequest("Invalid authority")
}

/**
 * Bounds of one request on an intercepted host. Bodies are buffered in memory before routing (a
 * passthrough forwards them whole), so the limits keep one connection from exhausting the App.
 */
internal object HttpLimits {
    const val MAX_LINE_BYTES = 16 * 1024
    const val MAX_HEADER_FIELDS = 128
    const val MAX_BODY_BYTES = 64 * 1024 * 1024
}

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
        val encoding = headers.values("Transfer-Encoding")
        val lengths = headers.values("Content-Length")
        if (encoding.isNotEmpty() && lengths.isNotEmpty()) badRequest("Conflicting request body framing")
        if (lengths.size > 1) badRequest("Multiple Content-Length headers")
        val length = lengths.firstOrNull()?.let {
            if (!decimal.matches(it)) badRequest("Invalid Content-Length")
            it.toIntOrNull()?.takeIf { length -> length <= HttpLimits.MAX_BODY_BYTES }
                ?: badRequest("Content-Length is too large")
        } ?: 0
        val chunked = encoding.singleOrNull()?.equals("chunked", ignoreCase = true) == true
        if (encoding.isNotEmpty() && !chunked) badRequest("Unsupported Transfer-Encoding")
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
            if (value.any { it.code in 0..31 && it != '\t' || it.code == 127 }) badRequest("Invalid header field value")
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
                    return bytes.toString(Charsets.ISO_8859_1.name())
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

internal fun badRequest(message: String): Nothing = throw RpcException(ErrorCode.BAD_REQUEST, message)

private fun carriesResponseLength(status: Int): Boolean = status !in 100..199 && status != 204

internal fun hasResponseBody(method: String, status: Int): Boolean =
    method != "HEAD" && carriesResponseLength(status) && status != 304

internal fun OutputStream.writeResponse(response: MitmResponse, method: String, close: Boolean) {
    val status = response.status
    val headers = response.headers.endToEnd().withoutLength()
    val framed = if (carriesResponseLength(status) && status != 304) {
        headers + ("Content-Length" to response.bodyLength.toString())
    } else {
        headers
    }
    writeHead(status, reason(status), framed, close)
    if (hasResponseBody(method, status)) response.writeBodyTo(this)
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
        write("${read.toString(16)}\r\n".toByteArray())
        write(buffer, 0, read)
        write("\r\n".toByteArray())
        flush()
    }
    write("0\r\n\r\n".toByteArray())
    flush()
}

internal fun textResponse(
    status: Int,
    body: String,
    contentType: String = "text/plain; charset=utf-8",
): MitmResponse = MitmResponse(status, listOf("Content-Type" to contentType), body.toByteArray())

private fun reason(status: Int): String = when (status) {
    200 -> "OK"
    400 -> "Bad Request"
    403 -> "Forbidden"
    404 -> "Not Found"
    405 -> "Method Not Allowed"
    500 -> "Internal Server Error"
    502 -> "Bad Gateway"
    else -> ""
}
