package app.tekit.protocol

import kotlinx.serialization.SerializationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import kotlinx.serialization.json.Json

class ProductTest {
    private fun bootstrapConfig(): BootstrapConfig = BootstrapConfig(
        version = BootstrapConfig.VERSION,
        config = DeviceConfig(
            serverUrl = "http://192.168.1.10:8080",
            token = "token",
            selfPackage = Endpoints.APP_PACKAGE,
            download = DownloadConfig("https", "api.changyan.com", "/tekit/apk/"),
            mitm = MitmConfig(listOf(MitmCert("*.changyan.com", "pem"))),
            vpnPackages = listOf("com.iflytek.mdmstore", "com.iflytek.mdmservice"),
        ),
        selfApp = MdmApp(
            appId = 1001,
            name = "tekit",
            packageName = Endpoints.APP_PACKAGE,
            downloadUrl = "https://api.changyan.com/tekit/apk/abc.apk",
            versionCode = 1,
            versionName = "0.1",
            size = 1024,
            rating = 4,
            signature = "aa",
            md5 = "abc",
        ),
        bootNetwork = BootNetworkConfig(
            apkPath = "/data/local/tmp/tekit.apk",
            spec = BootNetworkSpec(
                serverHost = "api.changyan.com",
                apkPathPrefix = "/tekit/apk/",
                targets = listOf("com.iflytek.mdmstore"),
                certs = listOf(MitmCert("*.changyan.com", "pem")),
            ),
        ),
    )

    @Test
    fun `bootstrap config round trips through the strict wire json`() {
        val config = bootstrapConfig()
        val text = WireJson.json.encodeToString(BootstrapConfig.serializer(), config)
        assertEquals(config, WireJson.json.decodeFromString(BootstrapConfig.serializer(), text))
    }

    @Test
    fun `unknown fields are rejected`() {
        val text = WireJson.json.encodeToString(BootstrapConfig.serializer(), bootstrapConfig())
        val withUnknown = text.replaceFirst("{", "{\"unexpected\":1,")
        assertThrows(SerializationException::class.java) {
            WireJson.json.decodeFromString(BootstrapConfig.serializer(), withUnknown)
        }
    }

    @Test
    fun `download url is built from the configured prefix`() {
        val download = DownloadConfig("https", "api.changyan.com", "/tekit/apk/")
        assertEquals("https://api.changyan.com/tekit/apk/0123.apk", download.url("0123"))
    }

    @Test
    fun `bootstrap status requires every field`() {
        val decoder = Json { ignoreUnknownKeys = false }
        val text = """{"phase":"mdm_written","detail":null,"updatedAt":1}"""
        assertEquals(
            BootstrapStatus(BootstrapPhase.MDM_WRITTEN, null, 1),
            decoder.decodeFromString(BootstrapStatus.serializer(), text),
        )
        assertThrows(SerializationException::class.java) {
            decoder.decodeFromString(BootstrapStatus.serializer(), """{"phase":"mdm_written"}""")
        }
    }
}
