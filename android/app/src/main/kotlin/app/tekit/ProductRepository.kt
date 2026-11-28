package app.tekit

import android.app.Application
import app.tekit.protocol.Endpoints
import app.tekit.protocol.AppConfig
import app.tekit.protocol.Catalog
import app.tekit.protocol.CatalogApp
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Methods
import app.tekit.protocol.PackageParams
import app.tekit.protocol.RpcException
import app.tekit.protocol.WireJson
import app.tekit.vpn.AppStateStore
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

/** Server and daemon calls the App's product screens need. All failures are [RpcException]. */
internal class ProductRepository(private val application: Application) {
    private val installer = MdmInstaller(application)
    private val localCatalog = LocalCatalog(application)
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    suspend fun catalog(config: AppConfig): List<CatalogApp> = withContext(Dispatchers.IO) {
        val merged = LinkedHashMap<String, CatalogApp>()
        for (base in config.catalogs) {
            val catalog = getJson(manifestUrl(base), Catalog.serializer())
            for (app in catalog.apps) {
                val tagged = app.copy(source = app.source ?: catalog.name ?: base)
                val current = merged[app.packageName]
                if (current == null || tagged.versionCode > current.versionCode) {
                    merged[app.packageName] = tagged
                }
            }
        }
        merged.values.sortedBy { it.name.lowercase() }
    }

    /**
     * Downloads or copies the APK, writes the MDM row to both databases and installs through the
     * OEM broadcast; teksystemd refreshes the OEM whitelist once the package is installed.
     * Downloading first keeps a network failure from leaving a half-installed MDM row behind.
     */
    suspend fun install(available: AvailableApp, displayName: String? = null) {
        val apk = fetchApk(available)
        SystemdConnection.call(Methods.SystemdMdmUpsert, available.toMdmApp(displayName))
        try {
            installer.install(apk, available.md5)
        } catch (failure: RpcException) {
            // A request that may have executed must keep its MDM row: the install can still
            // complete after a timeout, and removing the row would also remove the whitelist entry.
            if (!failure.code.mayHaveExecuted) {
                try {
                    SystemdConnection.call(Methods.SystemdMdmRemove, PackageParams(available.packageName))
                } catch (cleanup: RpcException) {
                    failure.addSuppressed(cleanup)
                }
            }
            throw failure
        }
    }

    /** Removes the MDM row from both databases and uninstalls the package; teksystemd refreshes the whitelist. */
    suspend fun remove(packageName: String) {
        SystemdConnection.call(Methods.SystemdMdmRemove, PackageParams(packageName))
        SystemdConnection.call(Methods.SystemdUninstall, PackageParams(packageName))
    }

    /** Returns the APK for [available], downloading it when it is not a locally imported one. */
    suspend fun fetchApk(available: AvailableApp): File = withContext(Dispatchers.IO) {
        if (available.local) {
            return@withContext localCatalog.copyToApkDir(available.md5)
        }
        val directory = AppStateStore.apkDir(application)
        directory.mkdirs()
        val target = directory.resolve("${available.md5}.apk")
        if (target.isFile && target.length() == available.size) {
            val existing = try {
                md5Hex(target)
            } catch (failure: IOException) {
                null
            }
            if (existing == available.md5) return@withContext target
        }

        val url = available.downloadUrl
            ?: Endpoints.downloadUrl(available.md5)
        val temp = directory.resolve("${available.md5}.apk.tmp")
        try {
            val request = Request.Builder().url(url.toHttpUrl()).build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw httpError(response, request.url.toString())
                temp.outputStream().use { output -> response.body.byteStream().copyTo(output) }
            }
            val actual = md5Hex(temp)
            if (actual != available.md5) {
                throw RpcException(
                    ErrorCode.IO_ERROR,
                    "APK MD5 mismatch: server says ${available.md5}, downloaded $actual",
                )
            }
            if (available.size > 0 && temp.length() != available.size) {
                throw RpcException(
                    ErrorCode.IO_ERROR,
                    "APK size mismatch: expected ${available.size}, got ${temp.length()}",
                )
            }
            if (!temp.renameTo(target)) {
                target.delete()
                if (!temp.renameTo(target)) {
                    throw RpcException(ErrorCode.IO_ERROR, "could not move the APK into ${target.parent}")
                }
            }
        } catch (failure: IOException) {
            throw RpcException(ErrorCode.IO_ERROR, "could not download ${available.packageName}: ${failure.message}", failure)
        } finally {
            temp.delete()
        }
        target
    }

    /**
     * The catalog setting is the server root ending in `/`; the manifest path is fixed. No URL
     * guessing: an entry that does not end in `/` or is not http(s) is a configuration error.
     */
    private fun manifestUrl(base: String): HttpUrl {
        if (!base.endsWith('/')) {
            throw RpcException(ErrorCode.BAD_REQUEST, "应用目录地址必须以 / 结尾：$base")
        }
        return try {
            (base + MANIFEST_PATH).toHttpUrl()
        } catch (failure: IllegalArgumentException) {
            throw RpcException(ErrorCode.BAD_REQUEST, "无效的应用目录地址：$base", failure)
        }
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

    private companion object {
        const val MANIFEST_PATH = "api/v1/manifest"
    }
}
