package app.tekit.server

import app.tekit.protocol.BootNetworkSpec
import app.tekit.protocol.BootstrapPayload
import app.tekit.protocol.Catalog
import app.tekit.protocol.CatalogApp
import app.tekit.protocol.DeviceConfig
import app.tekit.protocol.DeviceRegistration
import app.tekit.protocol.MdmApp
import app.tekit.protocol.RegisterDeviceParams
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer

private val SIGNATURE_MD5 = Regex("[0-9a-fA-F]{32}")

/** The external boot network only intercepts the two MDM packages. */
private val BOOT_NETWORK_TARGETS = listOf("com.iflytek.mdmstore", "com.iflytek.mdmservice")

private const val APK_CONTENT_TYPE = "application/vnd.android.package-archive"

internal class TekitServer(
    private val config: ServerConfig,
    private val store: ServerStore,
) {
    private lateinit var http: HttpServer
    private lateinit var executor: ExecutorService

    fun start(listen: String, port: Int) {
        executor = Executors.newCachedThreadPool()
        http = HttpServer.create(InetSocketAddress(listen, port), 0)
        http.executor = executor
        http.createContext("/") { exchange -> handle(exchange) }
        http.start()
    }

    fun port(): Int = http.address.port

    fun stop() {
        http.stop(0)
        executor.shutdownNow()
    }

    private fun handle(exchange: HttpExchange) {
        try {
            route(exchange)
        } catch (e: HttpError) {
            trySendError(exchange, e.status, e.code, e.message)
        } catch (e: Exception) {
            e.printStackTrace()
            trySendError(exchange, 500, "INTERNAL", e.message ?: e::class.java.simpleName)
        } finally {
            exchange.close()
        }
    }

    /** A response may already be on the wire when the handler fails; nothing more can be sent. */
    private fun trySendError(exchange: HttpExchange, status: Int, code: String, message: String) {
        try {
            Http.sendError(exchange, status, code, message)
        } catch (e: Exception) {
            exchange.close()
        }
    }

    private fun route(exchange: HttpExchange) {
        val method = exchange.requestMethod
        val segments = exchange.requestURI.rawPath
            .split('/')
            .filter { it.isNotEmpty() }
            .map { Http.decodeSegment(it) }
        if (segments.size < 2 || segments[0] != "api" || segments[1] != "v1") throw notFound()
        val rest = segments.drop(2)
        when {
            method == "GET" && rest == listOf("health") -> handleHealth(exchange)
            method == "POST" && rest == listOf("devices") -> handleRegister(exchange)
            method == "GET" && rest.size == 3 && rest[0] == "devices" && rest[2] == "bootstrap" ->
                handleBootstrap(exchange, rest[1])
            method == "GET" && rest.size == 3 && rest[0] == "devices" && rest[2] == "config" ->
                handleDeviceConfig(exchange, rest[1])
            method == "GET" && rest == listOf("catalog") -> handleCatalog(exchange)
            method == "GET" && rest.size == 3 && rest[0] == "catalog" && rest[2] == "apk" ->
                handleApk(exchange, rest[1])
            rest.firstOrNull() == "admin" -> handleAdmin(exchange, method, rest.drop(1))
            else -> throw notFound()
        }
    }

    private fun handleHealth(exchange: HttpExchange) {
        Http.sendJson(exchange, 200, HealthResponse(1), HealthResponse.serializer())
    }

    private fun handleRegister(exchange: HttpExchange) {
        val params = Http.readJson(exchange, RegisterDeviceParams.serializer())
        Http.requireSafeSegment(params.serial, "serial")
        if (params.sdkInt < 0) throw HttpError(400, "BAD_REQUEST", "invalid sdkInt: ${params.sdkInt}")
        val registration = store.register(params, config.publicUrl)
        Http.sendJson(exchange, 200, registration, DeviceRegistration.serializer())
    }

    private fun handleDeviceConfig(exchange: HttpExchange, serial: String) {
        val device = authorizeDevice(exchange, serial)
        Http.sendJson(exchange, 200, effectiveConfig(device), DeviceConfig.serializer())
    }

    private fun handleBootstrap(exchange: HttpExchange, serial: String) {
        val device = authorizeDevice(exchange, serial)
        val deviceConfig = effectiveConfig(device)
        val self = store.latest(deviceConfig.selfPackage)
            ?: throw HttpError(404, "NOT_FOUND", "package ${deviceConfig.selfPackage} is not in the catalog")
        val payload = BootstrapPayload(
            config = deviceConfig,
            selfApp = MdmApp(
                appId = self.appId,
                name = self.name,
                packageName = deviceConfig.selfPackage,
                downloadUrl = deviceConfig.download.url(self.md5),
                versionCode = self.versionCode,
                versionName = self.versionName,
                size = self.size,
                rating = self.rating,
                signature = self.signature,
                md5 = self.md5,
            ),
            bootNetwork = BootNetworkSpec(
                serverHost = deviceConfig.download.host,
                apkPathPrefix = deviceConfig.download.pathPrefix,
                targets = BOOT_NETWORK_TARGETS,
                certs = deviceConfig.mitm.certs,
            ),
        )
        Http.sendJson(exchange, 200, payload, BootstrapPayload.serializer())
    }

    private fun handleCatalog(exchange: HttpExchange) {
        requireDeviceToken(exchange)
        Http.sendJson(exchange, 200, store.catalog(), Catalog.serializer())
    }

    private fun handleApk(exchange: HttpExchange, packageName: String) {
        requireDeviceToken(exchange)
        Http.requireSafeSegment(packageName, "package name")
        val app = store.latest(packageName)
            ?: throw HttpError(404, "NOT_FOUND", "package $packageName is not in the catalog")
        Http.sendFile(exchange, store.apkPath(packageName, app.versionCode), APK_CONTENT_TYPE)
    }

    private fun handleAdmin(exchange: HttpExchange, method: String, rest: List<String>) {
        requireAdmin(exchange)
        when {
            method == "GET" && rest == listOf("apps") ->
                Http.sendJson(exchange, 200, store.catalog(), Catalog.serializer())
            method == "PUT" && rest.size == 4 && rest[0] == "apps" ->
                handleUpload(exchange, rest[1], rest[2], rest[3])
            method == "DELETE" && rest.size == 2 && rest[0] == "apps" -> handleDeleteApp(exchange, rest[1])
            method == "GET" && rest == listOf("devices") ->
                Http.sendJson(exchange, 200, store.devices(), ListSerializer(DeviceSummary.serializer()))
            method == "PUT" && rest.size == 3 && rest[0] == "devices" && rest[2] == "config" ->
                handleSetDeviceConfig(exchange, rest[1])
            method == "DELETE" && rest.size == 2 && rest[0] == "devices" ->
                handleDeleteDevice(exchange, rest[1])
            else -> throw notFound()
        }
    }

    private fun handleUpload(exchange: HttpExchange, packageName: String, versionCodeText: String, versionName: String) {
        Http.requireSafeSegment(packageName, "package name")
        val versionCode = versionCodeText.toIntOrNull()
            ?: throw HttpError(400, "BAD_REQUEST", "invalid version code: $versionCodeText")
        if (versionCode < 0) throw HttpError(400, "BAD_REQUEST", "invalid version code: $versionCodeText")
        if (versionName.isBlank()) throw HttpError(400, "BAD_REQUEST", "empty version name")
        val params = Http.queryParameters(exchange)
        val appId = Http.queryInt(params, "appId")
        val rating = Http.queryInt(params, "rating")
        if (appId < 0) throw HttpError(400, "BAD_REQUEST", "invalid appId: $appId")
        if (rating < 0) throw HttpError(400, "BAD_REQUEST", "invalid rating: $rating")
        val signature = Http.queryString(params, "signature").lowercase()
        if (!SIGNATURE_MD5.matches(signature)) {
            throw HttpError(400, "BAD_REQUEST", "signature must be the hex MD5 of the signing certificate")
        }
        val metadata = AppMetadata(
            appId = appId,
            name = Http.queryString(params, "name"),
            versionCode = versionCode,
            versionName = versionName,
            rating = rating,
            signature = signature,
        )
        val app = store.upload(packageName, metadata, exchange.requestBody)
        Http.sendJson(exchange, 200, app, CatalogApp.serializer())
    }

    private fun handleDeleteApp(exchange: HttpExchange, packageName: String) {
        Http.requireSafeSegment(packageName, "package name")
        if (!store.deletePackage(packageName)) {
            throw HttpError(404, "NOT_FOUND", "package $packageName is not in the catalog")
        }
        Http.sendNoContent(exchange, 204)
    }

    private fun handleSetDeviceConfig(exchange: HttpExchange, serial: String) {
        Http.requireSafeSegment(serial, "serial")
        val override = Http.readJson(exchange, DeviceConfig.serializer())
        if (!store.setDeviceConfig(serial, override)) {
            throw HttpError(404, "NOT_FOUND", "unknown device $serial")
        }
        Http.sendJson(exchange, 200, override, DeviceConfig.serializer())
    }

    private fun handleDeleteDevice(exchange: HttpExchange, serial: String) {
        Http.requireSafeSegment(serial, "serial")
        if (!store.deleteDevice(serial)) throw HttpError(404, "NOT_FOUND", "unknown device $serial")
        Http.sendNoContent(exchange, 204)
    }

    private fun authorizeDevice(exchange: HttpExchange, serial: String): StoredDevice {
        Http.requireSafeSegment(serial, "serial")
        val token = Http.bearerToken(exchange)
        val device = store.deviceByToken(token)
            ?: throw HttpError(401, "UNAUTHORIZED", "unknown device token")
        if (device.info.serial != serial) {
            throw HttpError(403, "FORBIDDEN", "token does not belong to device $serial")
        }
        return device
    }

    private fun requireDeviceToken(exchange: HttpExchange) {
        val token = Http.bearerToken(exchange)
        if (store.deviceByToken(token) == null) {
            throw HttpError(401, "UNAUTHORIZED", "unknown device token")
        }
    }

    private fun requireAdmin(exchange: HttpExchange) {
        val token = Http.bearerToken(exchange)
        val actual = token.toByteArray(StandardCharsets.UTF_8)
        val expected = config.adminToken.toByteArray(StandardCharsets.UTF_8)
        if (!MessageDigest.isEqual(actual, expected)) {
            throw HttpError(401, "UNAUTHORIZED", "invalid admin token")
        }
    }

    /** The device override when the admin set one, the config defaults otherwise. */
    private fun effectiveConfig(device: StoredDevice): DeviceConfig = device.config ?: DeviceConfig(
        serverUrl = config.publicUrl,
        token = device.token,
        selfPackage = config.selfPackage,
        download = config.download,
        mitm = config.mitm,
        vpnPackages = config.vpnPackages,
    )

    private fun notFound(): HttpError = HttpError(404, "NOT_FOUND", "not found")
}
