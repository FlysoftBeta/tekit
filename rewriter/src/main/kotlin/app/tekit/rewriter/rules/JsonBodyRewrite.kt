package app.tekit.rewriter.rules

import app.tekit.rewriter.HttpLimits
import app.tekit.rewriter.OriginResponse
import app.tekit.rewriter.RewriterRequest
import app.tekit.rewriter.RewriterResponse
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Locale
import java.util.zip.GZIPInputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * The shared framing of a JSON answer rewrite: only a non-empty POST answer with HTTP 200 and an
 * identity or gzip body within the rewrite limit is changed. [name] prefixes the errors for a
 * body that cannot be read; returning null from [transform] keeps the origin answer.
 */
internal object JsonBodyRewrite {
    const val MAX_BODY_BYTES = HttpLimits.MAX_REWRITE_BODY_BYTES
    private const val JSON_CONTENT_TYPE = "application/json;charset=utf-8"

    fun rewrite(
        request: RewriterRequest,
        response: OriginResponse,
        name: String,
        transform: (JsonObject) -> JsonObject?,
    ): RewriterResponse? {
        if (request.method != "POST" || response.status != 200) return null
        if (response.body.isEmpty() || response.body.size > MAX_BODY_BYTES) return null
        val decoded = decode(response.headers, response.body, name) ?: return null
        if (decoded.size > MAX_BODY_BYTES) return null
        val root = parseObject(decoded, name)
        val rewritten = transform(root) ?: return null
        val body = Json.encodeToString(JsonElement.serializer(), rewritten)
        return RewriterResponse(response.status, responseHeaders(response.headers), body.toByteArray())
    }

    private fun parseObject(body: ByteArray, name: String): JsonObject {
        val element = try {
            Json.parseToJsonElement(body.toString(Charsets.UTF_8))
        } catch (error: IllegalArgumentException) {
            throw UnexpectedOriginResponse("$name: the body is not JSON", error)
        }
        return element as? JsonObject
            ?: throw UnexpectedOriginResponse("$name: the body is not a JSON object")
    }

    /** Decodes identity/gzip bodies; other encodings are left untouched (null). */
    private fun decode(headers: List<Pair<String, String>>, body: ByteArray, name: String): ByteArray? {
        val encodings = headers
            .filter { it.first.equals("Content-Encoding", ignoreCase = true) }
            .flatMap { it.second.split(',') }
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() }
        return when {
            encodings.isEmpty() || encodings == listOf("identity") -> body
            encodings == listOf("gzip") -> try {
                gunzip(body)
            } catch (error: IOException) {
                throw UnexpectedOriginResponse("$name: the gzip body is corrupt", error)
            }
            else -> null
        }
    }

    /**
     * Decompresses up to [MAX_BODY_BYTES] and returns null beyond that, so a compressed answer can
     * never grow into an unbounded buffer.
     */
    private fun gunzip(body: ByteArray): ByteArray? {
        GZIPInputStream(ByteArrayInputStream(body)).use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (output.size() + read > MAX_BODY_BYTES) return null
                output.write(buffer, 0, read)
            }
            return output.toByteArray()
        }
    }

    private fun responseHeaders(headers: List<Pair<String, String>>): List<Pair<String, String>> {
        val kept = headers.filterNot { (name, _) ->
            name.equals("Content-Encoding", ignoreCase = true) ||
                name.equals("Content-Length", ignoreCase = true)
        }
        return if (kept.any { it.first.equals("Content-Type", ignoreCase = true) }) {
            kept
        } else {
            kept + ("Content-Type" to JSON_CONTENT_TYPE)
        }
    }
}
