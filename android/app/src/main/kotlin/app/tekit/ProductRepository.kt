package app.tekit

import android.app.Application
import app.tekit.protocol.MdmApp
import app.tekit.protocol.MdmAppRow
import app.tekit.protocol.AppConfig
import app.tekit.protocol.Catalog
import app.tekit.protocol.CatalogApp
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Methods
import app.tekit.protocol.PackageParams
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

    /** The rows teksystemd has in `mdmservice.APP_INFO`; the App manages those rows without a catalog. */
    suspend fun managedRows(): List<MdmAppRow> = SystemdConnection.call(Methods.SystemdMdmApps, Unit)

    /**
     * Makes the APK available to the MITM at `files/apps/<md5>.apk` and installs it through the MDM
     * service. The caller has already guaranteed that the subscription carries a readable APK.
     */
    suspend fun install(config: AppConfig, subscription: Subscription, apk: File, displayName: String? = null) {
        val record = MdmApp(
            appId = subscription.appId,
            name = displayName?.takeIf { it.isNotBlank() } ?: subscription.name,
            packageName = subscription.packageName,
            downloadUrl = config.download.url(subscription.md5),
            versionCode = subscription.versionCode,
            versionName = subscription.versionName,
            size = apk.length(),
            rating = subscription.rating,
            signature = subscription.signature,
            md5 = subscription.md5,
        )
        SystemdConnection.call(Methods.SystemdMdmUpsert, record)
        installer.install(apk, subscription.md5)
        installer.refreshWhitelist()
    }

    suspend fun remove(packageName: String) {
        SystemdConnection.call(Methods.SystemdMdmRemove, PackageParams(packageName))
        installer.refreshWhitelist()
    }

    /** Returns the APK for [subscription], downloading it when it is not a locally imported one. */
    suspend fun fetchApk(config: AppConfig, subscription: Subscription): File = withContext(Dispatchers.IO) {
        if (subscription.local) {
            return@withContext localCatalog.copyToApkDir(subscription.md5)
        }
        val directory = DeviceConfigStore.apkDir(application)
        directory.mkdirs()
        val target = directory.resolve("${subscription.md5}.apk")
        if (target.isFile && target.length() == subscription.size) {
            val existing = try {
                md5Hex(target)
            } catch (failure: IOException) {
                null
            }
            if (existing == subscription.md5) return@withContext target
        }

        val url = subscription.downloadUrl
            ?: config.download.url(subscription.md5)
        val temp = directory.resolve("${subscription.md5}.apk.tmp")
        try {
            val request = Request.Builder().url(url.toHttpUrl()).build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw httpError(response, request.url.toString())
                temp.outputStream().use { output -> response.body.byteStream().copyTo(output) }
            }
            val actual = md5Hex(temp)
            if (actual != subscription.md5) {
                throw RpcException(
                    ErrorCode.IO_ERROR,
                    "APK MD5 mismatch: server says ${subscription.md5}, downloaded $actual",
                )
            }
            if (subscription.size > 0 && temp.length() != subscription.size) {
                throw RpcException(
                    ErrorCode.IO_ERROR,
                    "APK size mismatch: expected ${subscription.size}, got ${temp.length()}",
                )
            }
            if (!temp.renameTo(target)) {
                target.delete()
                if (!temp.renameTo(target)) {
                    throw RpcException(ErrorCode.IO_ERROR, "could not move the APK into ${target.parent}")
                }
            }
        } catch (failure: IOException) {
            throw RpcException(ErrorCode.IO_ERROR, "could not download ${subscription.packageName}: ${failure.message}", failure)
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
