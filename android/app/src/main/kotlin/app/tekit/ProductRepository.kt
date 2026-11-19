package app.tekit

import android.app.Application
import app.tekit.protocol.Catalog
import app.tekit.protocol.CatalogApp
import app.tekit.protocol.DeviceConfig
import app.tekit.protocol.DeviceInfo
import app.tekit.protocol.DeviceRegistration
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Methods
import app.tekit.protocol.MdmApp
import app.tekit.protocol.RegisterDeviceParams
import app.tekit.protocol.RpcException
import app.tekit.protocol.WireJson
import app.tekit.vpn.DeviceConfigStore
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/** Server and eng calls the App's product screens need. All failures are [RpcException]. */
internal class ProductRepository(private val application: Application) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    suspend fun register(serverUrl: String): DeviceConfig {
        val base = normalizeServer(serverUrl)
        val info: DeviceInfo = EngConnection.call(Methods.EngDeviceInfo, Unit)
        val registration: DeviceRegistration = postJson(
            url = base.newBuilder().addPathSegments("api/v1/devices").build(),
            body = WireJson.json.encodeToString(
                RegisterDeviceParams.serializer(),
                RegisterDeviceParams(info.serial, info.model, info.manufacturer, info.sdkInt),
            ),
            token = null,
            serializer = DeviceRegistration.serializer(),
        )
        val config: DeviceConfig = getJson(
            url = url(registration.serverUrl.toHttpUrl(), "api/v1/devices", registration.serial, "config"),
            token = registration.token,
            serializer = DeviceConfig.serializer(),
        )
        ProductRuntime.save(config)
        return config
    }

    suspend fun catalog(config: DeviceConfig): Catalog = getJson(
        url = url(config.serverUrl.toHttpUrl(), "api/v1/catalog"),
        token = config.token,
        serializer = Catalog.serializer(),
    )

    suspend fun managedPackages(): Set<String> =
        EngConnection.call(Methods.EngMdmPackages, Unit).packages.toSet()

    suspend fun select(config: DeviceConfig, app: CatalogApp) {
        val apk = download(config, app)
        val record = MdmApp(
            appId = app.appId,
            name = app.name,
            packageName = app.packageName,
            downloadUrl = config.download.url(app.md5),
            versionCode = app.versionCode,
            versionName = app.versionName,
            size = apk.length(),
            rating = app.rating,
            signature = app.signature,
            md5 = app.md5,
        )
        EngConnection.call(Methods.EngMdmUpsert, record)
    }

    suspend fun remove(packageName: String) {
        EngConnection.call(Methods.EngMdmRemove, app.tekit.protocol.PackageParams(packageName))
    }

    suspend fun download(config: DeviceConfig, app: CatalogApp): File = withContext(Dispatchers.IO) {
        val directory = DeviceConfigStore.apkDir(application)
        directory.mkdirs()
        val target = directory.resolve("${app.md5}.apk")
        if (target.isFile && target.length() == app.size) {
            val existing = try {
                md5(target)
            } catch (failure: IOException) {
                null
            }
            if (existing == app.md5) return@withContext target
        }

        val temp = directory.resolve("${app.md5}.apk.tmp")
        try {
            val request = Request.Builder()
                .url(url(config.serverUrl.toHttpUrl(), "api/v1/catalog", app.packageName, "apk"))
                .header("Authorization", "Bearer ${config.token}")
                .build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw httpError(response)
                temp.outputStream().use { output ->
                    response.body?.byteStream()?.copyTo(output) ?: throw RpcException(
                        ErrorCode.IO_ERROR, "server returned an empty APK",
                    )
                }
            }
            val md5 = md5(temp)
            if (md5 != app.md5) {
                throw RpcException(
                    ErrorCode.IO_ERROR,
                    "APK MD5 mismatch: server says ${app.md5}, downloaded $md5",
                )
            }
            if (temp.length() != app.size) {
                throw RpcException(ErrorCode.IO_ERROR, "APK size mismatch: expected ${app.size}, got ${temp.length()}")
            }
            if (!temp.renameTo(target)) {
                target.delete()
                if (!temp.renameTo(target)) {
                    throw RpcException(ErrorCode.IO_ERROR, "could not move the APK into ${target.parent}")
                }
            }
        } catch (failure: IOException) {
            throw RpcException(ErrorCode.IO_ERROR, "could not download ${app.packageName}: ${failure.message}", failure)
        } finally {
            temp.delete()
        }
        target
    }

    private suspend fun <T> getJson(url: HttpUrl, token: String, serializer: KSerializer<T>): T {
        val request = Request.Builder().url(url).header("Authorization", "Bearer $token").build()
        return executeJson(request, serializer)
    }

    private suspend fun <T> postJson(url: HttpUrl, body: String, token: String?, serializer: KSerializer<T>): T {
        val builder = Request.Builder()
            .url(url)
            .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
        if (token != null) builder.header("Authorization", "Bearer $token")
        return executeJson(builder.build(), serializer)
    }

    private suspend fun <T> executeJson(request: Request, serializer: KSerializer<T>): T = withContext(Dispatchers.IO) {
        val text = try {
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw httpError(response)
                response.body?.string() ?: throw RpcException(ErrorCode.PROTOCOL, "empty server response")
            }
        } catch (failure: IOException) {
            throw RpcException(ErrorCode.IO_ERROR, "server request failed: ${failure.message}", failure)
        }
        try {
            WireJson.json.decodeFromString(serializer, text)
        } catch (failure: IllegalArgumentException) {
            throw RpcException(ErrorCode.PROTOCOL, "invalid server JSON: ${failure.message}", failure)
        }
    }

    private fun httpError(response: Response): RpcException {
        val code = when (response.code) {
            400 -> ErrorCode.BAD_REQUEST
            401, 403 -> ErrorCode.PERMISSION_DENIED
            404 -> ErrorCode.NOT_FOUND
            else -> ErrorCode.IO_ERROR
        }
        val detail = try {
            response.body?.string()?.take(300)
        } catch (failure: IOException) {
            null
        }
        return RpcException(code, "server answered ${response.code}${detail?.let { ": $it" }.orEmpty()}")
    }

    private fun url(base: HttpUrl, vararg segments: String): HttpUrl {
        val builder = base.newBuilder()
        for (segment in segments) builder.addPathSegment(segment)
        return builder.build()
    }

    private fun normalizeServer(value: String): HttpUrl {
        val trimmed = value.trim().trimEnd('/')
        val parsed = try {
            trimmed.toHttpUrl()
        } catch (failure: IllegalArgumentException) {
            throw RpcException(ErrorCode.BAD_REQUEST, "invalid server URL: $value", failure)
        }
        if (parsed.scheme != "http" && parsed.scheme != "https") {
            throw RpcException(ErrorCode.BAD_REQUEST, "server URL must use http or https: $value")
        }
        return parsed
    }

    private fun md5(file: File): String {
        val digest = MessageDigest.getInstance("MD5")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
