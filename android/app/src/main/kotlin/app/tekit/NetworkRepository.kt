package app.tekit

import android.app.Application
import android.util.Base64
import android.util.Log
import app.tekit.protocol.AppListEntry
import app.tekit.protocol.AppListPayload
import app.tekit.protocol.AppListSyncResult
import app.tekit.protocol.AppListUploadBegin
import app.tekit.protocol.AppListUploadChunk
import app.tekit.protocol.AppConfig
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Methods
import app.tekit.protocol.NetworkStatus
import app.tekit.protocol.RpcException
import app.tekit.protocol.WireJson
import app.tekit.vpn.latestV7Record
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/** Result of one "update app list" run: the daemon counts plus the entries the App skipped. */
internal data class AppListRefresh(val dropped: Int, val sync: AppListSyncResult)

/**
 * The App's own half of the device network module. It replays the form body the VPN recorded for
 * `queryApplicationByConditionV7`, first trying the boot network's certificate-pinned passthrough
 * and otherwise requesting the origin directly (the App itself is excluded from the VPN),
 * normalises the OEM answer into [AppListPayload], and streams it gzip-compressed to teksystemd.
 */
internal class NetworkRepository(private val application: Application) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .build()

    suspend fun refreshAppList(config: AppConfig?): AppListRefresh = withContext(Dispatchers.IO) {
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
        val text = fetchAppListResponse(config, body)
        val parsed = parsePayload(text)
        val compressed = compress(parsed.payload)
        Log.i(
            TAG,
            "Uploading ${parsed.payload.dataList.size} apps (${parsed.dropped} dropped) as ${compressed.size} gzip bytes",
        )
        val sync = upload(compressed)
        AppListRefresh(dropped = parsed.dropped, sync = sync)
    }

    /**
     * Returns the raw OEM response. A valid bootnetwork status plus one passthrough frame wins;
     * any failure there means the bootnetwork is absent, so the origin is queried directly.
     */
    private suspend fun fetchAppListResponse(config: AppConfig?, body: ByteArray): String {
        val certificate = pinnedCertificate(config)
        if (certificate != null && probeBootNetwork(certificate)) {
            passthroughAppList(body, certificate)?.let { response ->
                return String(response, Charsets.UTF_8)
            }
            Log.i(TAG, "The bootnetwork passthrough returned no usable response; querying the origin")
        }
        return requestAppListDirectly(body)
    }

    /** Certificate-pinned `GET /status`; a valid answer proves the bootnetwork intercepts traffic. */
    private fun probeBootNetwork(certificate: X509Certificate): Boolean {
        val request = Request.Builder()
            .url(Endpoints.NETWORK_STATUS_URL)
            .header("Accept", "application/json")
            .build()
        return try {
            pinnedClient(certificate).newCall(request).execute().use { response ->
                if (!response.isSuccessful) return false
                val status = WireJson.json.decodeFromString(NetworkStatus.serializer(), response.body.string())
                status.network == Endpoints.NETWORK_STATUS_REQUIRED_NETWORK &&
                    status.role == Endpoints.NETWORK_ROLE_BOOT
            }
        } catch (failure: Exception) {
            Log.i(TAG, "No bootnetwork at ${Endpoints.NETWORK_STATUS_URL}: ${failure.message}")
            false
        }
    }

    /** Sends the recorded V7 request through the bootnetwork WebSocket and returns the raw body. */
    private suspend fun passthroughAppList(body: ByteArray, certificate: X509Certificate): ByteArray? =
        withContext(Dispatchers.IO) {
            val client = pinnedClient(certificate)
            val frame = buildJsonObject {
                put("id", JsonPrimitive(REQUEST_ID))
                put("method", JsonPrimitive("POST"))
                put("url", JsonPrimitive(Endpoints.MDM_APP_LIST_URL))
                put(
                    "headers",
                    buildJsonArray {
                        add(
                            buildJsonArray {
                                add(JsonPrimitive("Content-Type"))
                                add(JsonPrimitive(FORM_CONTENT_TYPE.toString()))
                            },
                        )
                        add(
                            buildJsonArray {
                                add(JsonPrimitive("Accept"))
                                add(JsonPrimitive("application/json"))
                            },
                        )
                    },
                )
                put("bodyBase64", JsonPrimitive(Base64.encodeToString(body, Base64.NO_WRAP)))
            }.toString()
            val reply = CompletableDeferred<String?>()
            val listener = object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    reply.complete(text)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(WEBSOCKET_NORMAL_CLOSURE, null)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    reply.complete(null)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    Log.i(TAG, "bootnetwork passthrough failed: ${t.message}")
                    reply.complete(null)
                }
            }
            val request = Request.Builder().url(Endpoints.NETWORK_PASSTHROUGH_URL).build()
            val socket = try {
                client.newWebSocket(request, listener)
            } catch (failure: IllegalArgumentException) {
                Log.w(TAG, "Could not open the bootnetwork passthrough", failure)
                return@withContext null
            }
            try {
                if (!socket.send(frame)) return@withContext null
                val text = withTimeoutOrNull(PASSTHROUGH_TIMEOUT_MS) { reply.await() }
                text?.let(::parsePassthroughResponse)
            } finally {
                socket.cancel()
            }
        }

    private fun parsePassthroughResponse(text: String): ByteArray? {
        val frame = try {
            LENIENT.parseToJsonElement(text) as? JsonObject
        } catch (failure: IllegalArgumentException) {
            Log.w(TAG, "Malformed bootnetwork passthrough frame", failure)
            null
        } ?: return null
        if (frame["id"]?.jsonPrimitive?.intOrNull == null) return null
        val status = frame["status"]?.jsonPrimitive?.intOrNull ?: return null
        if (status !in 200..299) {
            Log.i(TAG, "bootnetwork passthrough answered HTTP $status")
            return null
        }
        val encoded = frame["bodyBase64"]?.jsonPrimitive?.contentOrNull ?: return null
        return try {
            Base64.decode(encoded, Base64.DEFAULT)
        } catch (failure: IllegalArgumentException) {
            Log.w(TAG, "Malformed bootnetwork passthrough body", failure)
            null
        }
    }

    /** Fallback when no bootnetwork exists: the App is outside the VPN, so the origin is reachable. */
    private fun requestAppListDirectly(body: ByteArray): String {
        val request = Request.Builder()
            .url(Endpoints.MDM_APP_LIST_URL)
            .header("Accept", "application/json")
            .post(body.toRequestBody(FORM_CONTENT_TYPE))
            .build()
        return try {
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
    }

    private suspend fun upload(compressed: ByteArray): AppListSyncResult {
        SystemdConnection.call(Methods.SystemdAppListBegin, AppListUploadBegin(compressed.size))
        var index = 0
        var offset = 0
        while (offset < compressed.size) {
            val end = minOf(offset + CHUNK_BYTES, compressed.size)
            val chunk = AppListUploadChunk(
                index = index,
                base64 = Base64.encodeToString(compressed.copyOfRange(offset, end), Base64.NO_WRAP),
            )
            SystemdConnection.call(Methods.SystemdAppListChunk, chunk)
            offset = end
            index++
        }
        return SystemdConnection.call(Methods.SystemdAppListCommit, Unit)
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

    private fun compress(payload: AppListPayload): ByteArray {
        val json = WireJson.json.encodeToString(AppListPayload.serializer(), payload)
        val output = ByteArrayOutputStream()
        GZIPOutputStream(output).use { gzip -> gzip.write(json.toByteArray()) }
        return output.toByteArray()
    }

    /** Certificates from the App configuration, falling back to the compiled-in default. */
    private fun pinnedCertificate(config: AppConfig?): X509Certificate? {
        val entries = config?.mitm?.certs.orEmpty()
        val pem = entries.firstOrNull { matchesHost(it.hostPattern, Endpoints.NETWORK_HOST) }?.pem
            ?: BuildConfig.DEFAULT_MITM_PEM.takeIf { it.isNotEmpty() }
            ?: return null
        val block = CERTIFICATE_BLOCK.find(pem) ?: return null
        return try {
            val der = java.util.Base64.getMimeDecoder().decode(block.groupValues[1])
            CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(der)) as X509Certificate
        } catch (failure: Exception) {
            Log.w(TAG, "Could not parse the MITM certificate", failure)
            null
        }
    }

    private fun matchesHost(pattern: String, host: String): Boolean {
        val folded = pattern.lowercase()
        return folded == host.lowercase() ||
            (folded.startsWith("*.") && host.lowercase().endsWith(folded.substring(1)))
    }

    private fun pinnedClient(certificate: X509Certificate): OkHttpClient {
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("bootnetwork", certificate)
        }
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(store)
        }
        val trustManager = factory.trustManagers.filterIsInstance<X509TrustManager>().first()
        val context = SSLContext.getInstance("TLS").apply { init(null, factory.trustManagers, null) }
        return http.newBuilder()
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .sslSocketFactory(context.socketFactory, trustManager)
            .hostnameVerifier { _, _ -> true }
            .build()
    }

    private companion object {
        const val TAG = "NetworkRepository"
        const val REQUEST_ID = 1
        const val WEBSOCKET_NORMAL_CLOSURE = 1000
        const val CHUNK_BYTES = 256 * 1024
        const val PASSTHROUGH_TIMEOUT_MS = 30_000L
        val FORM_CONTENT_TYPE = "application/x-www-form-urlencoded".toMediaType()
        val CERTIFICATE_BLOCK = Regex("""-----BEGIN CERTIFICATE-----([A-Za-z0-9+/=\s]+)-----END CERTIFICATE-----""")
        val LENIENT = Json {
            ignoreUnknownKeys = true
            isLenient = true
        }
    }
}
