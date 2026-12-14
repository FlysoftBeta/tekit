package app.tekit

import app.tekit.protocol.AppListEntry
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** What one OEM response yielded, with the entries it was not possible to use. */
internal data class AppListDecodeResult(
    val entries: List<AppListEntry>,
    val unsupported: Int = 0,
    val emptyPackages: Int = 0,
    val duplicates: Int = 0,
    val invalid: Int = 0,
    val truncated: Int = 0,
) {
    val dropped: Int get() = unsupported + emptyPackages + duplicates + invalid + truncated
}

/**
 * Normalises the OEM application-list answer into the strict [AppListEntry] rows the daemon accepts.
 *
 * The OEM payload is external input: the JSON shape is read leniently (`list`/`dataList`, flat or
 * under `data`), field aliases of several SDK versions are accepted, and one malformed element does
 * not fail the whole response. The boundary is still strict in the other direction: every returned
 * entry has a valid package name, a positive version code, a non-negative size, a finite rating and
 * the 32 character lowercase md5/signature the daemon validates. Entries that cannot satisfy that
 * are counted and dropped.
 *
 * `devModels` lists the `Build.MODEL` values an element is for. An element for other models is
 * dropped before the validation and the duplicate check, so one package may have an element per
 * model. An element without any model is for every device.
 *
 * More than [MAX_ENTRIES] usable entries are truncated.
 */
internal object AppListDecoder {
    const val MAX_ENTRIES = 1024

    private const val MAX_PACKAGE_NAME_LENGTH = 255
    private const val MAX_NAME_LENGTH = 512
    private const val MAX_URL_LENGTH = 4096
    private const val MAX_VERSION_NAME_LENGTH = 256
    private val PACKAGE_NAME = Regex("[A-Za-z0-9._]{1,$MAX_PACKAGE_NAME_LENGTH}")
    private val HEX_32 = Regex("[0-9a-f]{32}")
    private val MODEL_SEPARATORS = charArrayOf(',', ';', '|', '，', '；', '、')
    private val LENIENT = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    /** [deviceModel] is the `Build.MODEL` of this device. */
    fun decode(text: String, deviceModel: String): AppListDecodeResult {
        val root = try {
            LENIENT.parseToJsonElement(text)
        } catch (failure: IllegalArgumentException) {
            throw RpcException(ErrorCode.PROTOCOL, "OEM 应用列表不是 JSON：${failure.message}", failure)
        }
        val list = root.findList()
            ?: throw RpcException(ErrorCode.PROTOCOL, "OEM 应用列表响应中没有 list/dataList 数组")
        if (list.isEmpty()) {
            throw RpcException(ErrorCode.PROTOCOL, "OEM 应用列表为空")
        }

        val entries = LinkedHashMap<String, AppListEntry>()
        var unsupported = 0
        var emptyPackages = 0
        var duplicates = 0
        var invalid = 0
        var truncated = 0
        for (element in list) {
            val item = element as? JsonObject
            if (item == null) {
                invalid++
                continue
            }
            if (!item.supports(deviceModel)) {
                unsupported++
                continue
            }
            val packageName = item.string("packageName") ?: item.string("package_name")
            if (packageName.isNullOrBlank()) {
                emptyPackages++
                continue
            }
            val entry = item.toEntry(packageName)
            if (entry == null) {
                invalid++
                continue
            }
            if (entries.containsKey(entry.packageName)) {
                duplicates++
                continue
            }
            if (entries.size >= MAX_ENTRIES) {
                truncated++
                continue
            }
            entries[entry.packageName] = entry
        }
        if (entries.isEmpty()) {
            throw RpcException(
                ErrorCode.PROTOCOL,
                "OEM 应用列表中没有可用条目（不支持本机型 $unsupported，空包名 $emptyPackages，重复 $duplicates，" +
                    "无效 $invalid，超出上限 $truncated）",
            )
        }
        return AppListDecodeResult(
            entries = entries.values.toList(),
            unsupported = unsupported,
            emptyPackages = emptyPackages,
            duplicates = duplicates,
            invalid = invalid,
            truncated = truncated,
        )
    }

    /** Accepts the flat shape, a `data` object and a bare array; [list] wins over [dataList]. */
    private fun JsonElement.findList(): JsonArray? = when (this) {
        is JsonArray -> this
        is JsonObject -> {
            (this["list"] as? JsonArray)
                ?: (this["dataList"] as? JsonArray)
                ?: (this["data"] as? JsonObject)?.let { data ->
                    (data["list"] as? JsonArray) ?: (data["dataList"] as? JsonArray)
                }
                ?: (this["data"] as? JsonArray)
        }
        else -> null
    }

    private fun JsonObject.supports(deviceModel: String): Boolean {
        val models = models(this["devModels"])
        return models.isEmpty() || models.any { it.equals(deviceModel.trim(), ignoreCase = true) }
    }

    /** The model names of an array, of a JSON array in a string, or of a separated string. */
    private fun models(value: JsonElement?): List<String> = when (value) {
        null, JsonNull -> emptyList()
        is JsonArray -> value.flatMap(::models)
        is JsonPrimitive -> {
            val text = value.content.trim()
            val nested = if (text.startsWith("[")) {
                try {
                    LENIENT.parseToJsonElement(text) as? JsonArray
                } catch (failure: IllegalArgumentException) {
                    null
                }
            } else {
                null
            }
            nested?.let(::models)
                ?: text.split(*MODEL_SEPARATORS).map(String::trim).filter { it.isNotEmpty() && it != "null" }
        }
        is JsonObject -> emptyList()
    }

    /** One element to a strict row, or null when a required fact is missing or out of bounds. */
    private fun JsonObject.toEntry(packageName: String): AppListEntry? {
        if (!packageName.matches(PACKAGE_NAME)) return null
        val versionCode = int("versionCode") ?: int("maxVersion") ?: return null
        if (versionCode <= 0) return null
        val md5 = string("md5")?.lowercase() ?: return null
        if (!md5.matches(HEX_32)) return null
        val signature = string("signature") ?: string("appSignature") ?: string("apkSign") ?: return null
        if (!signature.lowercase().matches(HEX_32)) return null
        val size = long("size") ?: 0L
        if (size < 0) return null
        val name = string("name") ?: string("appName") ?: packageName
        if (name.length > MAX_NAME_LENGTH) return null
        val iconUrl = string("iconUrl") ?: string("icon") ?: ""
        if (iconUrl.length > MAX_URL_LENGTH) return null
        val downloadUrl = string("downloadUrl") ?: string("appUrl") ?: ""
        if (downloadUrl.length > MAX_URL_LENGTH) return null
        val versionName = string("versionName") ?: ""
        if (versionName.length > MAX_VERSION_NAME_LENGTH) return null
        val rating = number("rating") ?: number("score") ?: 0.0
        return AppListEntry(
            appId = exactLong("appId") ?: exactLong("appVersionId") ?: 0L,
            name = name,
            iconUrl = iconUrl,
            packageName = packageName,
            downloadUrl = downloadUrl,
            signature = signature.lowercase(),
            md5 = md5,
            size = size,
            versionCode = versionCode,
            versionName = versionName,
            // A non-finite or Float-overflowing score would reject the whole upload at the daemon.
            rating = if (rating.isFinite() && rating.toFloat().isFinite()) rating else 0.0,
            source = int("source") ?: int("type") ?: 0,
        )
    }

    private fun JsonObject.primitive(name: String): JsonPrimitive? {
        val value = this[name] ?: return null
        if (value is JsonNull) return null
        return value as? JsonPrimitive
    }

    private fun JsonObject.string(name: String): String? =
        primitive(name)?.content?.trim()?.takeIf { it.isNotEmpty() && it != "null" }

    private fun JsonObject.int(name: String): Int? =
        primitive(name)?.content?.toDoubleOrNull()?.let { value ->
            if (value.isFinite() && value >= Int.MIN_VALUE && value <= Int.MAX_VALUE) {
                value.toInt()
            } else {
                null
            }
        }

    private fun JsonObject.long(name: String): Long? =
        primitive(name)?.content?.toDoubleOrNull()?.let { value ->
            if (value.isFinite() && value >= Long.MIN_VALUE && value <= Long.MAX_VALUE) {
                value.toLong()
            } else {
                null
            }
        }

    /** IDs may exceed 2^53, so the text form is parsed first and a double is only a fallback. */
    private fun JsonObject.exactLong(name: String): Long? {
        val text = primitive(name)?.content ?: return null
        return text.toLongOrNull() ?: text.toDoubleOrNull()?.let { value ->
            if (value.isFinite() && value >= Long.MIN_VALUE && value <= Long.MAX_VALUE) {
                value.toLong()
            } else {
                null
            }
        }
    }

    private fun JsonObject.number(name: String): Double? =
        primitive(name)?.content?.toDoubleOrNull()
}
