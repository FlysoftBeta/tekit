package app.tekit.primary.mdm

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
    val otherProduct: Int = 0,
    val emptyPackages: Int = 0,
    val duplicates: Int = 0,
    val invalid: Int = 0,
) {
    val dropped: Int get() = unsupported + otherProduct + emptyPackages + duplicates + invalid
}

/**
 * Maps the OEM application-list answer onto [AppListEntry] rows.
 *
 * The JSON shape is read leniently (`list`/`dataList`, flat or under `data`) and field aliases of
 * several SDK versions are accepted. Two filters select the elements for this device:
 * - `devModels` lists the `Build.MODEL` values an element is for;
 * - `proIds` lists the product lines an element is for, matched against the login's
 *   `userInfo.grantType`.
 * An empty or missing array does not restrict. Both run before the duplicate check, so one package
 * may have an element per model or product line.
 *
 * Every other field is copied as the OEM sends it; a missing field takes its default (empty text,
 * 0). An element is skipped only when it cannot make a catalogue row at all: it is not an object,
 * it has no package name, its package name is not an Android package name, or an earlier element
 * already has the package.
 */
internal object AppListDecoder {
    private val PACKAGE_NAME = Regex("[A-Za-z0-9._]{1,255}")
    private val LENIENT = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    /** [deviceModel] is the `Build.MODEL` of this device and [grantType] its product line. */
    fun decode(text: String, deviceModel: String, grantType: String): AppListDecodeResult {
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
        var otherProduct = 0
        var emptyPackages = 0
        var duplicates = 0
        var invalid = 0
        for (element in list) {
            val item = element as? JsonObject
            if (item == null) {
                invalid++
                continue
            }
            if (!item.listsOrUnrestricted("devModels", deviceModel, ignoreCase = true)) {
                unsupported++
                continue
            }
            if (!item.listsOrUnrestricted("proIds", grantType, ignoreCase = false)) {
                otherProduct++
                continue
            }
            val packageName = item.string("packageName") ?: item.string("package_name")
            if (packageName.isNullOrBlank()) {
                emptyPackages++
                continue
            }
            if (!packageName.matches(PACKAGE_NAME)) {
                invalid++
                continue
            }
            if (entries.containsKey(packageName)) {
                duplicates++
                continue
            }
            entries[packageName] = item.toEntry(packageName)
        }
        if (entries.isEmpty()) {
            throw RpcException(
                ErrorCode.PROTOCOL,
                "OEM 应用列表中没有可用条目（不支持本机型 $unsupported，其他产品线 $otherProduct，空包名 $emptyPackages，重复 $duplicates，" +
                    "包名无效 $invalid）",
            )
        }
        return AppListDecodeResult(
            entries = entries.values.toList(),
            unsupported = unsupported,
            otherProduct = otherProduct,
            emptyPackages = emptyPackages,
            duplicates = duplicates,
            invalid = invalid,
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

    /** True when the [field] array is empty or missing, or names [value]. */
    private fun JsonObject.listsOrUnrestricted(field: String, value: String, ignoreCase: Boolean): Boolean {
        val values = (this[field] as? JsonArray).orEmpty()
        return values.isEmpty() ||
            values.any { (it as? JsonPrimitive)?.content.equals(value, ignoreCase = ignoreCase) }
    }

    /** One element to a row; a missing field takes its default. */
    private fun JsonObject.toEntry(packageName: String): AppListEntry {
        val rating = number("rating") ?: number("score") ?: 0.0
        return AppListEntry(
            appId = exactLong("appId") ?: exactLong("appVersionId") ?: 0L,
            name = string("name") ?: string("appName") ?: packageName,
            iconUrl = string("iconUrl") ?: string("icon") ?: "",
            packageName = packageName,
            downloadUrl = string("downloadUrl") ?: string("appUrl") ?: "",
            signature = (string("signature") ?: string("appSignature") ?: string("apkSign") ?: "").lowercase(),
            md5 = (string("md5") ?: "").lowercase(),
            size = long("size") ?: 0L,
            versionCode = int("versionCode") ?: int("maxVersion") ?: 0,
            versionName = string("versionName") ?: "",
            // A non-finite or Float-overflowing score cannot be stored as the REAL rating column.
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
