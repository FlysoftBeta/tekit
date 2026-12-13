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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/** The two hiding-policy schemas. The xktptapi API omits every `class` field. */
enum class HidingStyle {
    /** `api.changyan.com`: new entries and models carry the OEM model `class`. */
    API,

    /** `xktptapi.changyan.com`: the same structure without `class`. */
    XKTPTAPI,
}

/**
 * Rewrites the OEM hiding-policy answer so the launcher hides every package tekit manages plus
 * tekit itself.
 *
 * The OEM backend groups hiding entries by level and the launcher applies the highest level. The
 * rewrite therefore inserts the packages into the group with the maximum `level`; entries already
 * present for the same package only have `hidingFlag` raised to 1 so they are not duplicated.
 */
object HidingRewrite {
    const val MAX_BODY_BYTES = HttpLimits.MAX_REWRITE_BODY_BYTES

    private const val APP_HIDE_CLASS = "com.iflytek.edu.mdm.model.AppHide"
    private const val APP_HIDE_MODEL_CLASS = "com.iflytek.edu.mdm.model.AppHideModel"
    private const val JSON_CONTENT_TYPE = "application/json;charset=utf-8"

    /**
     * Returns the rewritten answer, or null when nothing applies: not a POST, not HTTP 200, an
     * empty body, a payload `status` other than 200, an encoding other than identity/gzip, a body
     * over [MAX_BODY_BYTES] raw or decoded, no group with a numeric level, or nothing to add. A 200
     * answer that cannot be read as the expected JSON throws [UnexpectedOriginResponse]; a malformed
     * group entry is only skipped.
     *
     * [packages] is the complete hiding set; [Rules] adds tekit itself.
     */
    fun rewrite(
        request: RewriterRequest,
        response: OriginResponse,
        packages: List<String>,
        style: HidingStyle,
    ): RewriterResponse? {
        if (request.method != "POST" || response.status != 200) return null
        if (response.body.isEmpty() || response.body.size > MAX_BODY_BYTES) return null
        val decoded = decode(response.headers, response.body) ?: return null
        if (decoded.size > MAX_BODY_BYTES) return null
        val root = parseObject(decoded)
        val status = (root["status"] as? JsonPrimitive)?.contentOrNull
        if (status != null && status != "200") return null
        val data = root["data"] as? JsonArray
            ?: throw UnexpectedOriginResponse(
                "getHidingApps: data is ${root["data"]?.let { it::class.simpleName }}, not an array",
            )
        val wanted = packages.map(String::trim).filter(String::isNotEmpty).distinct()
        val rewritten = if (data.isEmpty()) {
            JsonArray(listOf(hidingModel(0, mergeHidingEntries(emptyList(), wanted, style), style)))
        } else {
            rewriteHighestLevel(data, wanted, style)
        } ?: return null
        val body = Json.encodeToString(
            JsonElement.serializer(),
            JsonObject(root + ("data" to rewritten)),
        )
        return RewriterResponse(response.status, responseHeaders(response.headers), body.toByteArray())
    }

    /**
     * Adds the packages to the group with the highest numeric level. Entries that are not objects or
     * have no numeric level are skipped and stay in the answer unchanged.
     */
    private fun rewriteHighestLevel(data: JsonArray, packages: List<String>, style: HidingStyle): JsonArray? {
        var highestLevel = Int.MIN_VALUE
        var highestIndex = -1
        data.forEachIndexed { index, element ->
            val item = element as? JsonObject ?: return@forEachIndexed
            val level = (item["level"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
                ?: return@forEachIndexed
            if (level > highestLevel) {
                highestLevel = level
                highestIndex = index
            }
        }
        if (highestIndex < 0) return null
        val item = data[highestIndex] as JsonObject
        val hidden = item["appHide"] as? JsonArray ?: JsonArray(emptyList())
        val merged = mergeHidingEntries(hidden.toList(), packages, style)
        if (merged == hidden.toList()) return null
        val result = data.toMutableList()
        result[highestIndex] = JsonObject(item + ("appHide" to JsonArray(merged)))
        return JsonArray(result)
    }

    /**
     * Adds missing entries and raises the hiding flag of existing ones. Returns the input list
     * unchanged when every package is already hidden.
     */
    private fun mergeHidingEntries(
        hides: List<JsonElement>,
        packages: List<String>,
        style: HidingStyle,
    ): List<JsonElement> {
        val result = hides.toMutableList()
        for (packageName in packages) {
            var found = false
            for (index in result.indices) {
                if (result[index].packageName() != packageName) continue
                found = true
                val item = result[index] as? JsonObject ?: continue
                val flag = (item["hidingFlag"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
                if (flag != 1) {
                    result[index] = JsonObject(item + ("hidingFlag" to JsonPrimitive(1)))
                }
            }
            if (!found) result += hidingEntry(packageName, style)
        }
        return result
    }

    private fun hidingEntry(packageName: String, style: HidingStyle): JsonObject = buildJsonObject {
        put("appName", JsonPrimitive(""))
        put("hidingFlag", JsonPrimitive(1))
        put("packageName", JsonPrimitive(packageName))
        if (style == HidingStyle.API) put("class", JsonPrimitive(APP_HIDE_CLASS))
    }

    private fun hidingModel(level: Int, appHide: List<JsonElement>, style: HidingStyle): JsonObject =
        buildJsonObject {
            put("appHide", JsonArray(appHide))
            put("level", JsonPrimitive(level))
            if (style == HidingStyle.API) put("class", JsonPrimitive(APP_HIDE_MODEL_CLASS))
        }

    private fun JsonElement.packageName(): String? =
        ((this as? JsonObject)?.get("packageName") as? JsonPrimitive)?.contentOrNull

    private fun parseObject(body: ByteArray): JsonObject {
        val element = try {
            Json.parseToJsonElement(body.toString(Charsets.UTF_8))
        } catch (error: IllegalArgumentException) {
            throw UnexpectedOriginResponse("getHidingApps: the body is not JSON", error)
        }
        return element as? JsonObject
            ?: throw UnexpectedOriginResponse("getHidingApps: the body is not a JSON object")
    }

    /** Decodes identity/gzip bodies; other encodings are left untouched (null). */
    private fun decode(headers: List<Pair<String, String>>, body: ByteArray): ByteArray? {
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
                throw UnexpectedOriginResponse("getHidingApps: the gzip body is corrupt", error)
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
