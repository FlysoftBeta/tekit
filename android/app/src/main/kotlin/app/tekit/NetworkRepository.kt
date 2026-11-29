package app.tekit

import android.app.Application
import android.util.Base64
import android.util.Log
import app.tekit.protocol.AppListApply
import app.tekit.protocol.AppListChangeKey
import app.tekit.protocol.AppListEntry
import app.tekit.protocol.AppListPayload
import app.tekit.protocol.AppListPlan
import app.tekit.protocol.AppListSyncResult
import app.tekit.protocol.AppListUploadBegin
import app.tekit.protocol.AppListUploadChunk
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Methods
import app.tekit.protocol.PassthroughRequest
import app.tekit.protocol.PassthroughResponse
import app.tekit.protocol.RpcException
import app.tekit.protocol.UploadLimits
import app.tekit.protocol.WireJson
import app.tekit.vpn.NetworkPassthrough
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream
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

/**
 * The planned changes of one "update app list" run, plus the entries the App left out: [dropped]
 * malformed or duplicate ones and [blocked] ones on the blocklist.
 */
internal data class AppListReview(val plan: AppListPlan, val dropped: Int, val blocked: Int)

/**
 * The App's half of the application-list refresh. It builds the OEM query from the current login
 * state, relays it through [NetworkPassthrough] (which decides where the request goes upstream),
 * normalises the OEM answer into [AppListPayload], streams it gzip-compressed to teksystemd and
 * gets the planned changes back; [applyAppList] then applies the ones the user selected.
 */
internal class NetworkRepository(private val application: Application) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .build()

    /**
     * Uploads the current server list and returns the changes it would make. The sync keeps the
     * MDM rows of [managedPackages] (installed by tekit) and ignores [blocklist] entirely.
     */
    suspend fun planAppList(
        managedPackages: List<String>,
        blocklist: Set<String>,
    ): AppListReview = withContext(Dispatchers.IO) {
        val login = SystemdConnection.call(Methods.SystemdIflyLogin, Unit)
        if (!login.loggedIn) {
            throw RpcException(
                ErrorCode.NOT_FOUND,
                application.getString(R.string.apps_update_list_not_logged_in),
            )
        }
        val text = fetchAppList(MdmApi().applicationList(login))
        val parsed = parsePayload(text, managedPackages, blocklist)
        val compressed = compress(parsed.payload)
        Log.i(
            TAG,
            "Uploading ${parsed.payload.dataList.size} apps (${parsed.dropped} dropped, ${parsed.blocked} blocked) " +
                "as ${compressed.size} gzip bytes",
        )
        upload(compressed)
        val plan = SystemdConnection.call(Methods.SystemdAppListPlan, Unit)
        AppListReview(plan = plan, dropped = parsed.dropped, blocked = parsed.blocked)
    }

    /** Applies the [selected] changes of the plan [planAppList] returned. */
    suspend fun applyAppList(selected: List<AppListChangeKey>): AppListSyncResult = withContext(Dispatchers.IO) {
        SystemdConnection.call(Methods.SystemdAppListApply, AppListApply(selected))
    }

    /** Relays one signed OEM request through the in-process listener and returns the origin body. */
    private fun fetchAppList(request: MdmRequest): String {
        val endpoint = try {
            NetworkPassthrough.ensureEndpoint()
        } catch (failure: IOException) {
            throw RpcException(
                ErrorCode.IO_ERROR,
                application.getString(R.string.apps_update_list_network_error, failure.message.orEmpty()),
                failure,
            )
        }
        val frame = PassthroughRequest(
            id = REQUEST_ID,
            method = "POST",
            url = "https://${Endpoints.NETWORK_HOST}${request.path}",
            headers = request.headers.map { listOf(it.first, it.second) },
            bodyBase64 = Base64.encodeToString(request.body, Base64.NO_WRAP),
        )
        val frameJson = WireJson.json.encodeToString(PassthroughRequest.serializer(), frame)
        val httpRequest = Request.Builder()
            .url("http://127.0.0.1:${endpoint.port}${Endpoints.PASSTHROUGH_PATH}")
            .header(Endpoints.PASSTHROUGH_TOKEN_HEADER, endpoint.token)
            .post(frameJson.toRequestBody(JSON_CONTENT_TYPE))
            .build()
        val text = try {
            http.newCall(httpRequest).execute().use { response ->
                if (!response.isSuccessful) {
                    throw RpcException(
                        ErrorCode.IO_ERROR,
                        application.getString(R.string.apps_update_list_passthrough_error, response.code),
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
        val reply = try {
            WireJson.json.decodeFromString(PassthroughResponse.serializer(), text)
        } catch (failure: IllegalArgumentException) {
            throw RpcException(
                ErrorCode.PROTOCOL,
                application.getString(R.string.apps_update_list_parse_error, failure.message.orEmpty()),
                failure,
            )
        }
        if (reply.id != REQUEST_ID) {
            throw RpcException(
                ErrorCode.PROTOCOL,
                application.getString(
                    R.string.apps_update_list_parse_error,
                    "unexpected passthrough response id ${reply.id}",
                ),
            )
        }
        if (reply.status !in 200..299) {
            throw RpcException(
                ErrorCode.IO_ERROR,
                application.getString(R.string.apps_update_list_http_error, reply.status),
            )
        }
        return try {
            String(Base64.decode(reply.bodyBase64, Base64.DEFAULT), Charsets.UTF_8)
        } catch (failure: IllegalArgumentException) {
            throw RpcException(
                ErrorCode.PROTOCOL,
                application.getString(R.string.apps_update_list_parse_error, failure.message.orEmpty()),
                failure,
            )
        }
    }

    private suspend fun upload(compressed: ByteArray) {
        SystemdConnection.call(Methods.SystemdAppListBegin, AppListUploadBegin(compressed.size))
        var index = 0
        var offset = 0
        while (offset < compressed.size) {
            val end = minOf(offset + UploadLimits.MAX_CHUNK_BYTES, compressed.size)
            val chunk = AppListUploadChunk(
                index = index,
                base64 = Base64.encodeToString(compressed.copyOfRange(offset, end), Base64.NO_WRAP),
            )
            SystemdConnection.call(Methods.SystemdAppListChunk, chunk)
            offset = end
            index++
        }
    }

    private data class ParsedPayload(val payload: AppListPayload, val dropped: Int, val blocked: Int)

    private fun parsePayload(text: String, managedPackages: List<String>, blocklist: Set<String>): ParsedPayload {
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
        var blocked = 0
        for (element in list) {
            val entry = (element as? JsonObject)?.toEntry()
            when {
                entry == null -> dropped++
                entry.packageName in blocklist -> blocked++
                entries.putIfAbsent(entry.packageName, entry) != null -> dropped++
            }
        }
        if (entries.isEmpty() && blocked == 0) {
            throw RpcException(ErrorCode.PROTOCOL, application.getString(R.string.apps_update_list_empty_list))
        }
        val keep = (managedPackages + blocklist).distinct()
        return ParsedPayload(AppListPayload(entries.values.toList(), keep), dropped, blocked)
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

    private fun compress(payload: AppListPayload): ByteArray {
        val json = WireJson.json.encodeToString(AppListPayload.serializer(), payload)
        val output = ByteArrayOutputStream()
        GZIPOutputStream(output).use { gzip -> gzip.write(json.toByteArray()) }
        return output.toByteArray()
    }

    private companion object {
        const val TAG = "NetworkRepository"
        const val REQUEST_ID = 1
        val JSON_CONTENT_TYPE = "application/json".toMediaType()
        val LENIENT = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }
    }
}
