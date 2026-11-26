package app.tekit

import android.app.Application
import app.tekit.protocol.AppConfig
import app.tekit.protocol.Catalog
import app.tekit.protocol.CatalogApp
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmApp
import app.tekit.protocol.MdmRemoteApp
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.WireJson
import app.tekit.vpn.DeviceConfigStore
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/** Server and eng calls the App's product screen needs. All failures are [RpcException]. */
internal class ProductRepository(private val application: Application) {
    private val installer = MdmInstaller(application)
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    suspend fun catalog(config: AppConfig): List<CatalogApp> = withContext(Dispatchers.IO) {
        val merged = LinkedHashMap<String, CatalogApp>()
        for (catalogUrl in config.catalogs) {
            val catalog = getJson(catalogUrl.toHttpUrl(), Catalog.serializer())
            for (app in catalog.apps) {
                val tagged = app.copy(source = app.source ?: catalog.name ?: catalogUrl)
                val current = merged[app.packageName]
                if (current == null || tagged.versionCode > current.versionCode) {
                    merged[app.packageName] = tagged
                }
            }
        }
        merged.values.sortedBy { it.name.lowercase() }
    }

    suspend fun managedPackages(): Set<String> =
        EngConnection.call(Methods.EngMdmPackages, Unit).packages.toSet()

    suspend fun select(config: AppConfig, app: CatalogApp, displayName: String? = null) {
        val apk = download(config, app)
        val record = MdmApp(
            appId = app.appId,
            name = displayName ?: app.name,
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
        remote(record, app.iconUrl)
        installer.install(apk, app.md5)
        installer.refreshWhitelist()
    }

    suspend fun upsert(app: MdmApp, apk: File) {
        EngConnection.call(Methods.EngMdmUpsert, app)
        remote(app, null)
        installer.install(apk, app.md5)
        installer.refreshWhitelist()
    }

    /** Writes REMOTE_APP_INFO for MDM policy consumers; install is App-driven. */
    private suspend fun remote(app: MdmApp, iconUrl: String?) {
        try {
            EngConnection.call(
                Methods.EngMdmRemote,
                MdmRemoteApp(
                    appId = app.appId.coerceAtLeast(1),
                    name = app.name,
                    packageName = app.packageName,
                    iconUrl = iconUrl ?: "",
                    downloadUrl = app.downloadUrl,
                    size = app.size,
                    versionCode = app.versionCode,
                    versionName = app.versionName,
                    rating = app.rating,
                    appType = 1,
                    forceInstall = 1,
                    forceInstallRank = 0,
                    type = 1,
                ),
            )
        } catch (failure: RpcException) {
            // The install path is App-driven; remote metadata is best-effort.
        }
    }

    suspend fun remove(packageName: String) {
        EngConnection.call(Methods.EngMdmRemove, app.tekit.protocol.PackageParams(packageName))
        installer.refreshWhitelist()
    }

    private suspend fun download(config: AppConfig, app: CatalogApp): File = withContext(Dispatchers.IO) {
        val directory = DeviceConfigStore.apkDir(application)
        directory.mkdirs()
        val target = directory.resolve("${app.md5}.apk")
        if (target.isFile && target.length() == app.size) {
            val existing = try {
                md5Hex(target)
            } catch (failure: IOException) {
                null
            }
            if (existing == app.md5) return@withContext target
        }

        val temp = directory.resolve("${app.md5}.apk.tmp")
        try {
            val request = Request.Builder()
                .url((app.apkUrl ?: throw RpcException(
                    ErrorCode.BAD_REQUEST,
                    "catalog has no APK URL for ${app.packageName}",
                )).toHttpUrl())
                .build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw httpError(response, request.url.toString())
                temp.outputStream().use { output ->
                    response.body.byteStream().copyTo(output)
                }
            }
            val actual = md5Hex(temp)
            if (actual != app.md5) {
                throw RpcException(
                    ErrorCode.IO_ERROR,
                    "APK MD5 mismatch: server says ${app.md5}, downloaded $actual",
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

    private suspend fun <T> getJson(url: HttpUrl, serializer: KSerializer<T>): T {
        val request = Request.Builder().url(url).build()
        return executeJson(request, serializer)
    }

    private suspend fun <T> executeJson(request: Request, serializer: KSerializer<T>): T = withContext(Dispatchers.IO) {
        val text = try {
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw httpError(response, request.url.toString())
                response.body.string()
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

    private fun httpError(response: Response, url: String): RpcException {
        val code = when (response.code) {
            400 -> ErrorCode.BAD_REQUEST
            401, 403 -> ErrorCode.PERMISSION_DENIED
            404 -> ErrorCode.NOT_FOUND
            else -> ErrorCode.IO_ERROR
        }
        val detail = try {
            response.body.string().take(300)
        } catch (failure: IOException) {
            null
        }
        return RpcException(code, "server answered ${response.code} for $url${detail?.let { ": $it" }.orEmpty()}")
    }

}
