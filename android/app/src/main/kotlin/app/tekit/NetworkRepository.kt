package app.tekit

import android.app.Application
import android.util.Log
import app.tekit.protocol.AppListEntry
import app.tekit.protocol.AppListPayload
import app.tekit.protocol.AppListSyncParams
import app.tekit.protocol.AppListSyncResult
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.WireJson
import app.tekit.vpn.latestV7Record
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** Result of one "update app list" run: the daemon counts plus the entries the App skipped. */
internal data class AppListRefresh(val dropped: Int, val sync: AppListSyncResult)

/**
 * The App's own half of the device network module: it replays the form body the VPN recorded for
 * `queryApplicationByConditionV7` directly (the App itself is excluded from the VPN), normalises
 * the OEM answer into [AppListPayload], and hands that file to teksystemd.
 */
internal class NetworkRepository(private val application: Application) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .build()

    suspend fun refreshAppList(): AppListRefresh = withContext(Dispatchers.IO) {
        val record = latestV7Record(application)
            ?: throw RpcException(
                ErrorCode.NOT_FOUND,
                application.getString(R.string.apps_update_list_no_record),
            )
        val body = try {
            record.readBytes()
        } catch (failure: IOException) {
            throw RpcException(ErrorCode.IO_ERROR, application.getString(R.string.apps_update_list_read_failed), failure)
        }
        val request = Request.Builder()
            .url(QUERY_URL)
            .header("Accept", "application/json")
            .post(body.toRequestBody(FORM_CONTENT_TYPE))
            .build()
        val text = try {
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw RpcException(
                        ErrorCode.IO_ERROR,
                        application.getString(R.string.apps_update_list_http_error, response.code),
                    )
                }
                response.body.string()
            }
        } catch (failure: IOException) {
            throw RpcException(
                ErrorCode.IO_ERROR,
                application.getString(R.string.apps_update_list_network_error, failure.message.orEmpty()),
                failure,
            )
        }
        val parsed = parsePayload(text)
        val file = writePayload(parsed.payload)
        Log.i(TAG, "Syncing ${parsed.payload.dataList.size} apps (${parsed.dropped} dropped) from ${file.name}")
        val sync = SystemdConnection.call(Methods.SystemdAppListSync, AppListSyncParams(file.absolutePath))
        AppListRefresh(dropped = parsed.dropped, sync = sync)
    }

    private data class ParsedPayload(val payload: AppListPayload, val dropped: Int)

    private fun parsePayload(text: String): ParsedPayload {
        val root = try {
            LENIENT.parseToJsonElement(text)
        } catch (failure: IllegalArgumentException) {
            throw RpcException(
                ErrorCode.PROTOCOL,
                application.getString(R.string.apps_update_list_parse_error, failure.message.orEmpty()),
                failure,
            )
        }
        val list = root.findList()
            ?: throw RpcException(ErrorCode.PROTOCOL, application.getString(R.string.apps_update_list_missing_list))
        val entries = LinkedHashMap<String, AppListEntry>()
        var dropped = 0
        for (element in list) {
            val entry = (element as? JsonObject)?.toEntry()
            if (entry == null || entries.putIfAbsent(entry.packageName, entry) != null) {
                dropped++
            }
        }
        if (entries.isEmpty()) {
            throw RpcException(ErrorCode.PROTOCOL, application.getString(R.string.apps_update_list_empty_list))
        }
        return ParsedPayload(AppListPayload(entries.values.toList()), dropped)
    }

    private fun JsonElement.findList(): JsonArray? = when (this) {
        is JsonArray -> this
        is JsonObject -> {
            (this["list"] as? JsonArray)
                ?: (this["dataList"] as? JsonArray)
                ?: ((this["data"] as? JsonObject)?.get("list") as? JsonArray)
                ?: ((this["data"] as? JsonObject)?.get("dataList") as? JsonArray)
                ?: (this["data"] as? JsonArray)
        }
        else -> null
    }

    /** Maps the OEM field names of one `list` element; unknown fields are ignored. */
    private fun JsonObject.toEntry(): AppListEntry? {
        val packageName = string("package_name") ?: string("packageName") ?: return null
        if (packageName.isBlank()) return null
        return AppListEntry(
            appId = int("appVersionId"),
            name = string("appName") ?: packageName,
            iconUrl = string("iconUrl").orEmpty(),
            packageName = packageName,
            downloadUrl = string("appUrl").orEmpty(),
            signature = string("apkSign").orEmpty(),
            md5 = string("md5").orEmpty(),
            size = long("size"),
            versionCode = int("maxVersion"),
            versionName = string("versionName").orEmpty(),
            rating = number("score"),
            showHiding = int("isHiding"),
            source = int("type"),
        )
    }

    private fun JsonObject.primitive(name: String): JsonPrimitive? {
        val value = this[name] ?: return null
        if (value is JsonNull) return null
        return value as? JsonPrimitive
    }

    private fun JsonObject.string(name: String): String? =
        primitive(name)?.content?.takeIf { it.isNotBlank() && it != "null" }

    private fun JsonObject.int(name: String): Int =
        primitive(name)?.content?.toDoubleOrNull()?.toInt() ?: 0

    private fun JsonObject.long(name: String): Long =
        primitive(name)?.content?.toDoubleOrNull()?.toLong() ?: 0L

    private fun JsonObject.number(name: String): Double =
        primitive(name)?.content?.toDoubleOrNull() ?: 0.0

    private fun writePayload(payload: AppListPayload): File {
        val directory = application.createDeviceProtectedStorageContext().filesDir.resolve(PAYLOAD_DIR)
        if (!directory.isDirectory && !directory.mkdirs()) {
            throw RpcException(ErrorCode.IO_ERROR, application.getString(R.string.apps_update_list_write_failed))
        }
        val target = directory.resolve(PAYLOAD_FILE)
        val text = WireJson.json.encodeToString(AppListPayload.serializer(), payload)
        try {
            target.writeText(text)
        } catch (failure: IOException) {
            throw RpcException(
                ErrorCode.IO_ERROR,
                application.getString(R.string.apps_update_list_write_failed),
                failure,
            )
        }
        return target
    }

    private companion object {
        const val TAG = "NetworkRepository"
        const val PAYLOAD_DIR = "applist"
        const val PAYLOAD_FILE = "payload.json"
        const val QUERY_PATH = "/mdm/dev/queryApplicationByConditionV7"
        val QUERY_URL = "https://${Endpoints.NETWORK_HOST}$QUERY_PATH"
        val FORM_CONTENT_TYPE = "application/x-www-form-urlencoded".toMediaType()
        val LENIENT = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }
    }
}
