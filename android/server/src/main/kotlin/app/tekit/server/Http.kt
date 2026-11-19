package app.tekit.server

import app.tekit.protocol.WireJson
import com.sun.net.httpserver.HttpExchange
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

@Serializable
internal data class ErrorResponse(val error: String, val message: String)

@Serializable
internal data class HealthResponse(val version: Int)

internal class HttpError(val status: Int, val code: String, override val message: String) : RuntimeException(message)

private const val MAX_JSON_BODY = 1 shl 20
private const val BEARER_PREFIX = "Bearer "
private val SAFE_SEGMENT = Regex("[A-Za-z0-9._-]+")

internal object Http {
    fun <T> readJson(exchange: HttpExchange, serializer: KSerializer<T>): T {
        val body = readBody(exchange)
        if (body.isEmpty()) throw HttpError(400, "BAD_REQUEST", "request body is empty")
        return try {
            WireJson.json.decodeFromString(serializer, body.toString(StandardCharsets.UTF_8))
        } catch (e: SerializationException) {
            throw HttpError(400, "BAD_REQUEST", "invalid JSON: ${e.message}")
        }
    }

    private fun readBody(exchange: HttpExchange): ByteArray {
        val declared = exchange.requestHeaders.getFirst("Content-Length")?.toLongOrNull()
        if (declared != null && declared > MAX_JSON_BODY) {
            throw HttpError(400, "BAD_REQUEST", "request body exceeds $MAX_JSON_BODY bytes")
        }
        val body = exchange.requestBody.readNBytes(MAX_JSON_BODY + 1)
        if (body.size > MAX_JSON_BODY) {
            throw HttpError(400, "BAD_REQUEST", "request body exceeds $MAX_JSON_BODY bytes")
        }
        return body
    }

    fun <T> sendJson(exchange: HttpExchange, status: Int, value: T, serializer: KSerializer<T>) {
        val body = WireJson.json.encodeToString(serializer, value).toByteArray(StandardCharsets.UTF_8)
        sendBytes(exchange, status, "application/json; charset=utf-8", body)
    }

    private fun sendBytes(exchange: HttpExchange, status: Int, contentType: String, body: ByteArray) {
        exchange.responseHeaders.set("Content-Type", contentType)
        exchange.sendResponseHeaders(status, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
    }

    fun sendFile(exchange: HttpExchange, path: Path, contentType: String) {
        exchange.responseHeaders.set("Content-Type", contentType)
        exchange.sendResponseHeaders(200, Files.size(path))
        exchange.responseBody.use { output -> Files.copy(path, output) }
    }

    fun sendError(exchange: HttpExchange, status: Int, code: String, message: String) {
        sendJson(exchange, status, ErrorResponse(code, message), ErrorResponse.serializer())
    }

    fun sendNoContent(exchange: HttpExchange, status: Int) {
        exchange.sendResponseHeaders(status, -1)
    }

    /** The device or admin token of the request; 401 when it is missing or malformed. */
    fun bearerToken(exchange: HttpExchange): String {
        val header = exchange.requestHeaders.getFirst("Authorization")
            ?: throw HttpError(401, "UNAUTHORIZED", "missing Authorization header")
        if (!header.startsWith(BEARER_PREFIX)) {
            throw HttpError(401, "UNAUTHORIZED", "expected an Authorization header with a Bearer token")
        }
        val token = header.substring(BEARER_PREFIX.length).trim()
        if (token.isEmpty()) throw HttpError(401, "UNAUTHORIZED", "empty Bearer token")
        return token
    }

    fun decodeSegment(segment: String): String =
        try {
            URLDecoder.decode(segment.replace("+", "%2B"), StandardCharsets.UTF_8)
        } catch (e: IllegalArgumentException) {
            throw HttpError(400, "BAD_REQUEST", "invalid path encoding: ${e.message}")
        }

    fun queryParameters(exchange: HttpExchange): Map<String, String> {
        val query = exchange.requestURI.rawQuery
        if (query.isNullOrEmpty()) return emptyMap()
        val params = mutableMapOf<String, String>()
        for (pair in query.split('&')) {
            if (pair.isEmpty()) continue
            val separator = pair.indexOf('=')
            val key = if (separator < 0) pair else pair.substring(0, separator)
            val value = if (separator < 0) "" else pair.substring(separator + 1)
            params[decodeQueryPart(key)] = decodeQueryPart(value)
        }
        return params
    }

    private fun decodeQueryPart(value: String): String =
        try {
            URLDecoder.decode(value, StandardCharsets.UTF_8)
        } catch (e: IllegalArgumentException) {
            throw HttpError(400, "BAD_REQUEST", "invalid query encoding: ${e.message}")
        }

    /** Rejects empty values, path separators and dot segments so they cannot escape the data dir. */
    fun requireSafeSegment(value: String, what: String): String {
        if (!SAFE_SEGMENT.matches(value) || value == "." || value == "..") {
            throw HttpError(400, "BAD_REQUEST", "invalid $what: $value")
        }
        return value
    }

    fun queryInt(params: Map<String, String>, name: String): Int {
        val value = requireQuery(params, name)
        return value.toIntOrNull() ?: throw HttpError(400, "BAD_REQUEST", "invalid $name: $value")
    }

    fun queryString(params: Map<String, String>, name: String): String = requireQuery(params, name)

    private fun requireQuery(params: Map<String, String>, name: String): String {
        val value = params[name] ?: throw HttpError(400, "BAD_REQUEST", "missing query parameter $name")
        if (value.isBlank()) throw HttpError(400, "BAD_REQUEST", "empty query parameter $name")
        return value
    }
}
