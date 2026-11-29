package app.tekit.mitm

import app.tekit.protocol.Endpoints
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.zip.GZIPInputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/**
 * Rewrites the `xktptapi.changyan.com` hiding-policy answer. It carries the same levels and
 * `appHide` entries as [HidingApps] but omits every `class` field, so new entries and a new empty
 * model match that shape instead of the main API's model classes.
 */
internal object XktptapiHidingApps {
    const val MDM_PATH = "/mdm/getHidingApps"
    const val SMDM_PATH = "/smdm/getHidingApps"

    private const val MAX_BODY_BYTES = 4 * 1024 * 1024

    /**
     * Returns the rewritten answer, or null when the origin answer is not the expected POST/200
     * JSON or nothing changed. [managedPackages] are the packages installed by tekit; tekit itself
     * is always added.
     */
    fun rewrite(
        request: MitmRequest,
        response: OriginResponse,
        managedPackages: List<String>,
    ): MitmResponse? {
        if (request.method != "POST" || response.status != 200) {
            return null
        }
        if (response.body.isEmpty() || response.body.size > MAX_BODY_BYTES) {
            return null
        }
        val decoded = decode(response.headers, response.body) ?: return null
        if (decoded.size > MAX_BODY_BYTES) {
            return null
        }
        val root = parseObject(decoded) ?: return null
        val status = (root["status"] as? JsonPrimitive)?.contentOrNull
        if (status != null && status != "200") {
            return null
        }
        val data = root["data"] as? JsonArray ?: return null
        val packages = buildList {
            add(Endpoints.APP_PACKAGE)
            addAll(managedPackages)
        }.map(String::trim).filter(String::isNotEmpty).distinct()
        val rewritten = if (data.isEmpty()) {
            JsonArray(listOf(hidingModel(0, mergeHidingEntries(emptyList(), packages))))
        } else {
            rewriteHighestLevel(data, packages)
        } ?: return null
        val body = Json.encodeToString(JsonElement.serializer(), JsonObject(root + ("data" to rewritten)))
        return MitmResponse(response.status, responseHeaders(response.headers), body.toByteArray())
    }

    /** Adds the packages to the first group with the highest numeric level. */
    private fun rewriteHighestLevel(data: JsonArray, packages: List<String>): JsonArray? {
        var highestLevel = Int.MIN_VALUE
        var highestIndex = -1
        data.forEachIndexed { index, element ->
            val item = element as? JsonObject ?: return null
            val level = (item["level"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: return null
            if (level > highestLevel) {
                highestLevel = level
                highestIndex = index
            }
        }
        if (highestIndex < 0) {
            return null
        }
        val item = data[highestIndex] as JsonObject
        val hidden = item["appHide"] as? JsonArray ?: JsonArray(emptyList())
        val merged = mergeHidingEntries(hidden.toList(), packages)
        if (merged == hidden.toList()) {
            return null
        }
        val result = data.toMutableList()
        result[highestIndex] = JsonObject(item + ("appHide" to JsonArray(merged)))
        return JsonArray(result)
    }

    /**
     * Adds missing entries and raises the hiding flag of existing ones. New entries carry only the
     * fields this API sends; existing entries keep their own fields.
     */
    private fun mergeHidingEntries(hides: List<JsonElement>, packages: List<String>): List<JsonElement> {
        val result = hides.toMutableList()
        for (packageName in packages) {
            var found = false
            for (index in result.indices) {
                if (result[index].packageName() != packageName) {
                    continue
                }
                found = true
                val item = result[index] as? JsonObject ?: continue
                val flag = (item["hidingFlag"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
                if (flag != 1) {
                    result[index] = JsonObject(item + ("hidingFlag" to JsonPrimitive(1)))
                }
            }
            if (!found) {
                result += buildJsonObject {
                    put("appName", JsonPrimitive(""))
                    put("hidingFlag", JsonPrimitive(1))
                    put("packageName", JsonPrimitive(packageName))
                }
            }
        }
        return result
    }

    private fun hidingModel(level: Int, appHide: List<JsonElement>): JsonObject = buildJsonObject {
        put("appHide", JsonArray(appHide))
        put("level", JsonPrimitive(level))
    }

    private fun JsonElement.packageName(): String? =
        ((this as? JsonObject)?.get("packageName") as? JsonPrimitive)?.contentOrNull

    private fun parseObject(body: ByteArray): JsonObject? = try {
        Json.parseToJsonElement(body.toString(Charsets.UTF_8)) as? JsonObject
    } catch (error: IllegalArgumentException) {
        null
    }

    /** Decodes the body when the answer is identity or gzip; other encodings are left untouched. */
    private fun decode(headers: List<Pair<String, String>>, body: ByteArray): ByteArray? {
        val encodings = headers
            .filter { it.first.equals("Content-Encoding", ignoreCase = true) }
            .flatMap { it.second.split(',') }
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
        return when {
            encodings.isEmpty() || encodings == listOf("identity") -> body
            encodings == listOf("gzip") -> try {
                GZIPInputStream(ByteArrayInputStream(body)).use { it.readBytes() }
            } catch (error: IOException) {
                null
            }
            else -> null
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
            kept + ("Content-Type" to "application/json;charset=utf-8")
        }
    }
}
