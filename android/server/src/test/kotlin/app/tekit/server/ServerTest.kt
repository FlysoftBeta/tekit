package app.tekit.server

import app.tekit.protocol.BootstrapPayload
import app.tekit.protocol.Catalog
import app.tekit.protocol.CatalogApp
import app.tekit.protocol.DeviceConfig
import app.tekit.protocol.DeviceRegistration
import app.tekit.protocol.DownloadConfig
import app.tekit.protocol.MitmCert
import app.tekit.protocol.MitmConfig
import app.tekit.protocol.RegisterDeviceParams
import app.tekit.protocol.WireJson
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

private const val ADMIN_TOKEN = "test-admin-token"
private const val SELF_PACKAGE = "app.tekit"
private const val SIGNATURE = "0123456789abcdef0123456789abcdef"
private const val MDM_STORE = "com.iflytek.mdmstore"
private const val MDM_SERVICE = "com.iflytek.mdmservice"

class ServerTest {
    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var dataDir: Path
    private lateinit var config: ServerConfig
    private lateinit var server: TekitServer
    private val client: HttpClient = HttpClient.newHttpClient()

    @Before
    fun setUp() {
        dataDir = temp.newFolder("data").toPath()
        config = ServerConfig(
            version = ServerConfig.VERSION,
            publicUrl = "http://tekit.test",
            adminToken = ADMIN_TOKEN,
            selfPackage = SELF_PACKAGE,
            download = DownloadConfig("https", "api.changyan.com", "/tekit/apk/"),
            vpnPackages = listOf(MDM_STORE, MDM_SERVICE),
            mitm = MitmConfig(listOf(MitmCert("*.changyan.com", "-----BEGIN CERTIFICATE-----\ncert\n-----END CERTIFICATE-----"))),
        )
        server = TekitServer(config, ServerStore(dataDir))
        server.start("127.0.0.1", 0)
    }

    @After
    fun tearDown() {
        server.stop()
    }

    @Test
    fun `health returns the protocol version without a token`() {
        val response = request("GET", "/api/v1/health")
        assertEquals(200, response.status)
        assertEquals("""{"version":1}""", response.text())
    }

    @Test
    fun `register is idempotent and persisted`() {
        val first = register("SN-1", model = "Pixel", manufacturer = "Google", sdkInt = 34)
        assertEquals("SN-1", first.serial)
        assertEquals(config.publicUrl, first.serverUrl)
        assertTrue(first.token.isNotBlank())

        val second = register("SN-1", model = "Ignored")
        assertEquals(first.token, second.token)
        assertEquals(first, second)

        assertTrue(Files.exists(dataDir.resolve("devices").resolve("SN-1.json")))
        val reloaded = ServerStore(dataDir)
        assertEquals("Pixel", reloaded.deviceByToken(first.token)?.info?.model)
    }

    @Test
    fun `device endpoints only accept the token of that device`() {
        val device = register("SN-1")
        assertEquals(401, request("GET", "/api/v1/devices/SN-1/bootstrap").status)
        assertEquals(401, request("GET", "/api/v1/devices/SN-1/config", token = "not-a-token").status)
        assertEquals(401, request("GET", "/api/v1/catalog").status)

        val other = register("SN-2")
        val forbidden = request("GET", "/api/v1/devices/SN-2/bootstrap", token = device.token)
        assertEquals(403, forbidden.status)
        assertEquals("FORBIDDEN", decode(ErrorResponse.serializer(), forbidden).error)

        // The token is right but the catalog does not have the self package yet.
        assertEquals(404, request("GET", "/api/v1/devices/SN-1/bootstrap", token = device.token).status)

        upload(SELF_PACKAGE, 1, "1.0", "apk".toByteArray())
        assertEquals(200, request("GET", "/api/v1/devices/SN-1/bootstrap", token = device.token).status)
        assertEquals(401, request("GET", "/api/v1/catalog").status)
        assertEquals(403, request("GET", "/api/v1/devices/SN-1/config", token = other.token).status)
    }

    @Test
    fun `admin endpoints require the admin token`() {
        assertEquals(401, request("GET", "/api/v1/admin/apps").status)
        assertEquals(401, request("GET", "/api/v1/admin/devices", token = "wrong").status)
        val upload = request(
            "PUT",
            "/api/v1/admin/apps/com.example.tool/1/1.0?appId=1&name=Tool&rating=4&signature=$SIGNATURE",
            "apk".toByteArray(),
        )
        assertEquals(401, upload.status)
    }

    @Test
    fun `uploaded apks are served byte for byte and the catalog keeps the highest version`() {
        val v1 = "first apk body".toByteArray()
        val v2 = "second apk body, longer than the first".toByteArray()
        val first = upload("com.example.tool", 1, "1.0", v1, appId = 7, name = "Tool One")
        assertEquals(200, first.status)
        val app = decode(CatalogApp.serializer(), first)
        assertEquals("com.example.tool", app.packageName)
        assertEquals(7, app.appId)
        assertEquals("Tool One", app.name)
        assertEquals(1, app.versionCode)
        assertEquals("1.0", app.versionName)
        assertEquals(v1.size.toLong(), app.size)
        assertEquals(md5Hex(v1), app.md5)
        assertEquals(SIGNATURE, app.signature)

        assertEquals(200, upload("com.example.tool", 2, "2.0", v2, appId = 7, name = "Tool Two").status)
        val device = register("SN-1")

        val catalog = decode(Catalog.serializer(), request("GET", "/api/v1/catalog", token = device.token))
        assertEquals(1, catalog.apps.size)
        assertEquals(2, catalog.apps[0].versionCode)
        assertEquals("2.0", catalog.apps[0].versionName)
        assertEquals(md5Hex(v2), catalog.apps[0].md5)

        val adminCatalog = decode(Catalog.serializer(), request("GET", "/api/v1/admin/apps", token = ADMIN_TOKEN))
        assertEquals(catalog, adminCatalog)

        val download = request("GET", "/api/v1/catalog/com.example.tool/apk", token = device.token)
        assertEquals(200, download.status)
        assertArrayEquals(v2, download.body)

        assertEquals(404, request("GET", "/api/v1/catalog/com.example.missing/apk", token = device.token).status)
    }

    @Test
    fun `upload requires the metadata query parameters`() {
        val path = "/api/v1/admin/apps/com.example.tool/1/1.0"
        assertEquals(400, request("PUT", path, "apk".toByteArray(), token = ADMIN_TOKEN).status)
        assertEquals(
            400,
            request("PUT", "$path?appId=1&name=Tool&rating=4&signature=not-hex", "apk".toByteArray(), token = ADMIN_TOKEN).status,
        )
        assertEquals(
            400,
            request("PUT", "$path?appId=1&name=Tool&rating=4&signature=$SIGNATURE", byteArrayOf(), token = ADMIN_TOKEN).status,
        )
    }

    @Test
    fun `bootstrap describes the download and the boot network`() {
        val apk = "tekit apk bytes".toByteArray()
        upload(SELF_PACKAGE, 12, "1.2", apk, appId = 42, name = "tekit")
        val device = register("SN-1")

        val response = request("GET", "/api/v1/devices/SN-1/bootstrap", token = device.token)
        assertEquals(200, response.status)
        val payload = decode(BootstrapPayload.serializer(), response)

        assertEquals(config.publicUrl, payload.config.serverUrl)
        assertEquals(device.token, payload.config.token)
        assertEquals(SELF_PACKAGE, payload.config.selfPackage)
        assertEquals(config.download, payload.config.download)
        assertEquals(config.mitm, payload.config.mitm)
        assertEquals(config.vpnPackages, payload.config.vpnPackages)

        assertEquals(SELF_PACKAGE, payload.selfApp.packageName)
        assertEquals(42, payload.selfApp.appId)
        assertEquals("tekit", payload.selfApp.name)
        assertEquals(12, payload.selfApp.versionCode)
        assertEquals("1.2", payload.selfApp.versionName)
        assertEquals(apk.size.toLong(), payload.selfApp.size)
        assertEquals(md5Hex(apk), payload.selfApp.md5)
        assertEquals(SIGNATURE, payload.selfApp.signature)
        assertEquals("https://api.changyan.com/tekit/apk/${md5Hex(apk)}.apk", payload.selfApp.downloadUrl)
        assertEquals(config.download.url(payload.selfApp.md5), payload.selfApp.downloadUrl)

        assertEquals("api.changyan.com", payload.bootNetwork.serverHost)
        assertEquals("/tekit/apk/", payload.bootNetwork.apkPathPrefix)
        assertEquals(listOf(MDM_STORE, MDM_SERVICE), payload.bootNetwork.targets)
        assertEquals(config.mitm.certs, payload.bootNetwork.certs)
    }

    @Test
    fun `device config override wins over the defaults and is persisted`() {
        val device = register("SN-1")
        val other = register("SN-2")

        val defaults = decode(
            DeviceConfig.serializer(),
            request("GET", "/api/v1/devices/SN-1/config", token = device.token),
        )
        assertEquals(config.publicUrl, defaults.serverUrl)
        assertEquals(device.token, defaults.token)
        assertEquals(SELF_PACKAGE, defaults.selfPackage)
        assertEquals(config.download, defaults.download)
        assertEquals(config.mitm, defaults.mitm)
        assertEquals(config.vpnPackages, defaults.vpnPackages)

        val override = overrideConfig()
        val put = request(
            "PUT",
            "/api/v1/admin/devices/SN-1/config",
            WireJson.json.encodeToString(DeviceConfig.serializer(), override).toByteArray(StandardCharsets.UTF_8),
            token = ADMIN_TOKEN,
        )
        assertEquals(200, put.status)
        assertEquals(override, decode(DeviceConfig.serializer(), put))
        val stored = decode(DeviceConfig.serializer(), request("GET", "/api/v1/devices/SN-1/config", token = device.token))
        assertEquals(override, stored)

        val otherDefaults = decode(
            DeviceConfig.serializer(),
            request("GET", "/api/v1/devices/SN-2/config", token = other.token),
        )
        assertEquals(other.token, otherDefaults.token)
        assertEquals(config.publicUrl, otherDefaults.serverUrl)

        val devices = decode(
            ListSerializer(DeviceSummary.serializer()),
            request("GET", "/api/v1/admin/devices", token = ADMIN_TOKEN),
        )
        assertEquals(2, devices.size)
        assertEquals(override, devices.single { it.serial == "SN-1" }.config)
        assertNull(devices.single { it.serial == "SN-2" }.config)

        assertEquals(override, ServerStore(dataDir).device("SN-1")?.config)

        val unknown = request(
            "PUT",
            "/api/v1/admin/devices/UNKNOWN/config",
            WireJson.json.encodeToString(DeviceConfig.serializer(), override).toByteArray(StandardCharsets.UTF_8),
            token = ADMIN_TOKEN,
        )
        assertEquals(404, unknown.status)
    }

    @Test
    fun `strict json rejects unknown and missing fields`() {
        val unknownField = """{"serial":"SN-1","model":"M","manufacturer":"X","sdkInt":34,"extra":true}"""
        val rejected = request("POST", "/api/v1/devices", unknownField.toByteArray(StandardCharsets.UTF_8))
        assertEquals(400, rejected.status)
        assertEquals("BAD_REQUEST", decode(ErrorResponse.serializer(), rejected).error)

        val missingField = """{"serial":"SN-1","model":"M","manufacturer":"X"}"""
        assertEquals(400, request("POST", "/api/v1/devices", missingField.toByteArray(StandardCharsets.UTF_8)).status)
        assertEquals(400, request("POST", "/api/v1/devices", """{"serial":""".toByteArray(StandardCharsets.UTF_8)).status)

        register("SN-1")
        val valid = WireJson.json.encodeToString(DeviceConfig.serializer(), overrideConfig())
        val withExtra = valid.dropLast(1) + ""","extra":1}"""
        val configRejected = request(
            "PUT",
            "/api/v1/admin/devices/SN-1/config",
            withExtra.toByteArray(StandardCharsets.UTF_8),
            token = ADMIN_TOKEN,
        )
        assertEquals(400, configRejected.status)
    }

    @Test
    fun `admin deletes remove apps and devices`() {
        val device = register("SN-1")
        upload("com.example.tool", 1, "1.0", "apk".toByteArray())

        assertEquals(204, request("DELETE", "/api/v1/admin/apps/com.example.tool", token = ADMIN_TOKEN).status)
        val catalog = decode(Catalog.serializer(), request("GET", "/api/v1/catalog", token = device.token))
        assertTrue(catalog.apps.isEmpty())
        assertTrue(!Files.exists(dataDir.resolve("apps").resolve("com.example.tool")))
        assertEquals(404, request("GET", "/api/v1/catalog/com.example.tool/apk", token = device.token).status)
        assertEquals(404, request("DELETE", "/api/v1/admin/apps/com.example.tool", token = ADMIN_TOKEN).status)

        assertEquals(204, request("DELETE", "/api/v1/admin/devices/SN-1", token = ADMIN_TOKEN).status)
        assertEquals(401, request("GET", "/api/v1/devices/SN-1/config", token = device.token).status)
        assertTrue(!Files.exists(dataDir.resolve("devices").resolve("SN-1.json")))
        assertEquals(404, request("DELETE", "/api/v1/admin/devices/SN-1", token = ADMIN_TOKEN).status)
    }

    @Test
    fun `unknown paths and methods answer with a json 404`() {
        val response = request("GET", "/api/v2/health")
        assertEquals(404, response.status)
        assertEquals("NOT_FOUND", decode(ErrorResponse.serializer(), response).error)
        assertEquals(404, request("GET", "/public").status)
        assertEquals(404, request("GET", "/api/v1/devices", token = ADMIN_TOKEN).status)
    }

    private data class Response(val status: Int, val body: ByteArray) {
        fun text(): String = body.toString(StandardCharsets.UTF_8)
    }

    private fun request(method: String, path: String, body: ByteArray? = null, token: String? = null): Response {
        val builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${server.port()}$path"))
        if (body != null) builder.header("Content-Type", "application/json")
        if (token != null) builder.header("Authorization", "Bearer $token")
        val publisher = if (body == null) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofByteArray(body)
        val response = client.send(builder.method(method, publisher).build(), HttpResponse.BodyHandlers.ofByteArray())
        return Response(response.statusCode(), response.body())
    }

    private fun <T> decode(serializer: KSerializer<T>, response: Response): T {
        assertNotNull(response.body)
        return WireJson.json.decodeFromString(serializer, response.text())
    }

    private fun register(
        serial: String,
        model: String = "Test",
        manufacturer: String = "TeKit",
        sdkInt: Int = 34,
    ): DeviceRegistration {
        val body = WireJson.json.encodeToString(
            RegisterDeviceParams.serializer(),
            RegisterDeviceParams(serial, model, manufacturer, sdkInt),
        ).toByteArray(StandardCharsets.UTF_8)
        val response = request("POST", "/api/v1/devices", body)
        assertEquals(200, response.status)
        return decode(DeviceRegistration.serializer(), response)
    }

    private fun upload(
        packageName: String,
        versionCode: Int,
        versionName: String,
        body: ByteArray,
        appId: Int = 1001,
        name: String = "App",
        rating: Int = 4,
    ): Response {
        val query = "appId=$appId&name=${encode(name)}&rating=$rating&signature=$SIGNATURE"
        val path = "/api/v1/admin/apps/$packageName/$versionCode/${encode(versionName)}?$query"
        return request("PUT", path, body, token = ADMIN_TOKEN)
    }

    private fun overrideConfig(): DeviceConfig = DeviceConfig(
        serverUrl = "http://override.test:9000",
        token = "override-token",
        selfPackage = "app.tekit.override",
        download = DownloadConfig("http", "download.test", "/apk/"),
        mitm = MitmConfig(listOf(MitmCert("*.test", "PEM"))),
        vpnPackages = listOf("com.example.a", "com.example.b"),
    )

    private fun encode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8)

    private fun md5Hex(bytes: ByteArray): String = toHex(MessageDigest.getInstance("MD5").digest(bytes))
}
