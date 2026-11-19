package app.tekit.e2e

import android.content.Intent
import app.tekit.EngConnection
import app.tekit.MainActivity
import app.tekit.protocol.AlwaysOnVpn
import app.tekit.protocol.DeviceConfig
import app.tekit.protocol.DownloadConfig
import app.tekit.protocol.Methods
import app.tekit.protocol.MitmCert
import app.tekit.protocol.MitmConfig
import app.tekit.vpn.AppFilterMode
import app.tekit.vpn.DeviceConfigStore
import app.tekit.vpn.ProfileStore
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnSettings
import app.tekit.vpn.VpnSettingsStore
import app.tekit.vpn.VpnState
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runners.MethodSorters

@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class VpnTest {
    @Test
    fun vpn09aConfiguresTheProduct() = runBlocking {
        val pem = javaClass.getResourceAsStream("/e2e/certs/example.com-key.pem")!!
            .use { it.readBytes().toString(Charsets.UTF_8) }
        val config = DeviceConfig(
            serverUrl = "http://127.0.0.1:1",
            token = "e2e-token",
            selfPackage = APP,
            download = DownloadConfig("http", "example.com", "/tekit/apk/"),
            mitm = MitmConfig(listOf(MitmCert("example.com", pem))),
            vpnPackages = listOf("com.iflytek.mdmstore", "com.iflytek.mdmservice"),
        )
        DeviceConfigStore(appContext).save(config)
        VpnSettingsStore(appContext).save(VpnSettings(1, AppFilterMode.ALL, emptyList()))

        val bytes = "tekit e2e apk\n".toByteArray()
        val md5 = MessageDigest.getInstance("MD5").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val directory = DeviceConfigStore.apkDir(appContext)
        directory.mkdirs()
        directory.resolve("$md5.apk").writeBytes(bytes)
        appContext.cacheDir.resolve("e2e-apk-md5").writeText(md5)
        appContext.cacheDir.resolve("e2e-apk-size").writeText(bytes.size.toString())
        evidence("product config saved, APK $md5.${bytes.size}")
    }

    @Test
    fun vpn10aSetsAlwaysOn() = runBlocking {
        EngConnection.call(Methods.EngSetAlwaysOnVpn, AlwaysOnVpn(APP, false, emptyList()))
        evidence("Always-on set to $APP")
    }

    @Test
    fun vpn10bReadsAlwaysOn() = runBlocking {
        assertEquals(AlwaysOnVpn(APP, false, emptyList()), EngConnection.call(Methods.EngGetAlwaysOnVpn, Unit))
        evidence("Always-on read back as $APP")
    }

    @Test
    fun vpn10cRunsWithoutConsent() = runBlocking {
        assertNull("VpnService.prepare must require no consent dialog", VpnController.consentIntent(appContext))
        if (withTimeoutOrNull(4_000) { running() } == null) {
            val intent = Intent(appContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val activity = instrumentation.startActivitySync(intent)
            instrumentation.runOnMainSync { VpnController.start(activity) }
        }
        evidence("Consent already granted, VPN Running on ${running().controller}")
    }

    @Test
    fun vpn11ShellRoutes() = runBlocking {
        running()
        appContext.cacheDir.resolve("e2e-apk-md5").readText().let { evidence("APK md5 $it") }
        hostCheck("vpn-routes")
    }

    @Test
    fun vpn12Controller() = runBlocking {
        val live = running()
        val version = request(live, "/version")
        assertTrue(JSONObject(version).getString("version").isNotBlank())
        val index = request(live, "/ui/")
        val bundledIndex = appContext.assets.open("yacd/index.html").bufferedReader().use { it.readText() }
        assertEquals(bundledIndex, index)
        evidence("/version $version, /ui/ matches the bundled yacd index")
    }

    @Test
    fun vpn13ProfileReload() = runBlocking {
        val live = running()
        val file = ProfileStore(appContext).homeDir.resolve("profile.yaml")
        val original = file.takeIf { it.exists() }?.readBytes()
        val error = VpnController.saveProfile(appContext, "rules: [")
        assertNotNull("Expected mihomo's validation error", error)
        assertTrue(error.orEmpty().contains("yaml", ignoreCase = true))
        assertArrayEquals(original, file.takeIf { it.exists() }?.readBytes())
        assertEquals(live, running())

        val domain = "e2e-${UUID.randomUUID()}.invalid"
        val valid = "proxies: []\nrules:\n  - DOMAIN,$domain,REJECT\n  - MATCH,DIRECT\n"
        assertNull(VpnController.saveProfile(appContext, valid))
        assertEquals(valid, file.readText())
        assertEquals(live, running())
        val rules = JSONObject(request(live, "/rules")).getJSONArray("rules")
        assertTrue((0 until rules.length()).any { index ->
            rules.getJSONObject(index).getString("payload") == domain
        })
        evidence("Invalid profile left file unchanged ($error), reloaded rule $domain visible in /rules")
        hostCheck("vpn-reload")
    }

    @Test
    fun vpn14aDisablesAlwaysOn() = runBlocking {
        val disabled = AlwaysOnVpn(null, false, emptyList())
        EngConnection.call(Methods.EngSetAlwaysOnVpn, disabled)
        assertEquals(disabled, EngConnection.call(Methods.EngGetAlwaysOnVpn, Unit))
        evidence("Always-on unset")
    }

    @Test
    fun vpn14bStopsVpn() = runBlocking {
        VpnController.stop(appContext)
        check(withTimeoutOrNull(12_000) { VpnController.state.first { it == VpnState.Stopped } } != null) {
            "Expected VPN Stopped; last state: ${VpnController.state.value}"
        }
        evidence("VPN Stopped")
        hostCheck("vpn-stopped")
    }

    private suspend fun running(): VpnState.Running = withTimeoutOrNull(15_000) {
        when (val state = VpnController.state.first { it is VpnState.Running || it is VpnState.Failed }) {
            is VpnState.Running -> state
            is VpnState.Failed -> error(state.message)
            else -> error("Unexpected VPN state $state")
        }
    } ?: error("Expected VPN Running; last state: ${VpnController.state.value}")

    private suspend fun request(live: VpnState.Running, path: String): String = withContext(Dispatchers.IO) {
        val connection = URL("http://${live.controller}$path").openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 5_000
            connection.readTimeout = 5_000
            connection.setRequestProperty("Authorization", "Bearer ${live.secret}")
            assertEquals(path, 200, connection.responseCode)
            connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }
}
