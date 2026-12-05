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
 * Rewrites the OEM hiding-policy answer so the launcher hides every package tekit manages plus
 * tekit itself.
 *
 * The OEM backend groups hiding entries by level and the launcher applies the highest level. The
 * rewrite therefore inserts the packages into the group with the maximum `level`; entries already
 * present for the same package only have `hidingFlag` raised to 1 so they are not duplicated.
 */
internal object HidingApps {
    const val PATH = "/mdm/getHidingApps"

    private const val MAX_BODY_BYTES = 4 * 1024 * 1024
    private const val APP_HIDE_CLASS = "com.iflytek.edu.mdm.model.AppHide"
    private const val APP_HIDE_MODEL_CLASS = "com.iflytek.edu.mdm.model.AppHideModel"

    /**
     * Returns the rewritten answer, or null when nothing applies: not a POST, not HTTP 200, a
     * payload `status` other than 200, an encoding other than identity/gzip, or nothing to add. A 200
     * answer that cannot be read as the expected JSON throws [UnexpectedOriginResponse]. [managedPackages] are the packages installed by tekit; tekit itself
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
        val root = parseObject(decoded)
        val status = (root["status"] as? JsonPrimitive)?.contentOrNull
        if (status != null && status != "200") {
            return null
        }
        val data = root["data"] as? JsonArray
            ?: throw UnexpectedOriginResponse("getHidingApps: data is ${root["data"]?.let { it::class.simpleName }}, not an array")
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
            val item = element as? JsonObject
                ?: throw UnexpectedOriginResponse("getHidingApps: data[$index] is not an object")
            val level = (item["level"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
                ?: throw UnexpectedOriginResponse("getHidingApps: data[$index].level ${item["level"]} is not a number")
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
     * Adds missing entries and raises the hiding flag of existing ones. Returns the input list
     * unchanged when every package is already hidden.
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
                    put("class", JsonPrimitive(APP_HIDE_CLASS))
                }
            }
        }
        return result
    }

    private fun hidingModel(level: Int, appHide: List<JsonElement>): JsonObject = buildJsonObject {
        put("appHide", JsonArray(appHide))
        put("level", JsonPrimitive(level))
        put("class", JsonPrimitive(APP_HIDE_MODEL_CLASS))
    }

    private fun JsonElement.packageName(): String? =
        ((this as? JsonObject)?.get("packageName") as? JsonPrimitive)?.contentOrNull

    private fun parseObject(body: ByteArray): JsonObject {
        val element = try {
            Json.parseToJsonElement(body.toString(Charsets.UTF_8))
        } catch (error: IllegalArgumentException) {
            throw UnexpectedOriginResponse("getHidingApps: the body is not JSON", error)
        }
        return element as? JsonObject ?: throw UnexpectedOriginResponse("getHidingApps: the body is not a JSON object")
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
                throw UnexpectedOriginResponse("getHidingApps: the gzip body is corrupt", error)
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
