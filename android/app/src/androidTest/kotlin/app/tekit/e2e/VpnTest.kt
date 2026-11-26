package app.tekit.e2e

import android.content.Intent
import app.tekit.MainActivity
import app.tekit.protocol.AppConfig
import app.tekit.protocol.DownloadConfig
import app.tekit.protocol.MitmCert
import app.tekit.protocol.MitmConfig
import app.tekit.protocol.MockToggles
import app.tekit.vpn.DeviceConfigStore
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnState
import app.tekit.vpn.latestV7Record
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runners.MethodSorters

/**
 * Device-side network module: the VPN starts without any catalog, the MITM answers the network
 * status check, the app-list query is rejected and recorded, and the five mocks follow the App's
 * toggles.
 */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class VpnTest {
    @Test
    fun vpn10ConfiguresTheProductWithoutCatalogs() = runBlocking {
        val pem = javaClass.getResourceAsStream("/e2e/certs/example.com-key.pem")!!
            .use { it.readBytes().toString(Charsets.UTF_8) }
        val config = AppConfig(
            catalogs = emptyList(),
            download = DownloadConfig("https", "api.changyan.com", "/tekit/apk/"),
            mitm = MitmConfig(listOf(MitmCert("example.com", pem))),
            mocks = MockToggles(),
        )
        DeviceConfigStore(appContext).save(config)
        assertEquals(emptyList<String>(), DeviceConfigStore(appContext).read()?.catalogs)
        evidence("product config saved without catalogs")
    }

    @Test
    fun vpn11StartsWithoutCatalog() = runBlocking {
        assertNull("VpnService.prepare must require no consent dialog", VpnController.consentIntent(appContext))
        if (VpnController.state.value !is VpnState.Running) {
            if (withTimeoutOrNull(4_000) { running() } == null) {
                val intent = Intent(appContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                instrumentation.startActivitySync(intent)
                instrumentation.runOnMainSync { VpnController.start(appContext) }
            }
        }
        val live = running()
        evidence("VPN Running without catalogs, MITM port ${live.mitmPort}")
    }

    @Test
    fun vpn12MitmAnswersTheNetworkStatusCheck() = runBlocking {
        val live = running()
        val response = withContext(Dispatchers.IO) {
            probeMitm(live.mitmPort, "api.changyan.com", method = "GET", path = STATUS_PATH)
        }
        assertEquals(200, response.status)
        assertEquals("application/json;charset=utf-8", response.headers["content-type"])
        assertEquals("""{"network":"tekit","role":"device","version":1}""", response.body)
        evidence("MITM status route: ${response.body}")
    }

    @Test
    fun vpn13ApplicationQueryIsRejectedAndRecorded() = runBlocking {
        val live = running()
        val body = "app=1&page=0&keyword=tekit"
        val response = withContext(Dispatchers.IO) {
            probeMitm(
                live.mitmPort,
                "api.changyan.com",
                method = "POST",
                path = QUERY_PATH,
                body = body,
                contentType = "application/x-www-form-urlencoded",
            )
        }
        assertEquals(403, response.status)
        val recorded = withTimeoutOrNull(5_000) {
            var found: java.io.File? = null
            while (found == null) {
                val file = latestV7Record(appContext)
                if (file != null && file.readText() == body) {
                    found = file
                } else {
                    delay(100)
                }
            }
            found
        }
        assertNotNull("the V7 form body must be recorded in device-protected files/network", recorded)
        evidence("V7 rejected with 403 and recorded to ${recorded?.name}")
    }

    @Test
    fun vpn14MocksFollowTheAppToggles() = runBlocking {
        val live = running()
        val config = checkNotNull(DeviceConfigStore(appContext).read()) { "device config is missing" }
        for ((path, asset) in MOCKS) {
            val expected = readMockAsset(asset)
            checkNotNull(expected) { "mock asset $asset is missing from the APK" }
            val response = withContext(Dispatchers.IO) {
                probeMitm(live.mitmPort, "api.changyan.com", method = "POST", path = path)
            }
            assertEquals(200, response.status)
            assertEquals("mock $asset must answer $path", expected.trim(), response.body.trim())
        }
        evidence("all five mocks answered while enabled")

        DeviceConfigStore(appContext).save(config.copy(mocks = MockToggles(false, false, false, false, false)))
        for ((path, asset) in MOCKS) {
            val mockBody = checkNotNull(readMockAsset(asset)).trim()
            val response = withContext(Dispatchers.IO) {
                probeMitm(live.mitmPort, "api.changyan.com", method = "POST", path = path)
            }
            assertTrue(
                "disabled mock $path must pass through instead of answering the mock",
                response.status != 200 || response.body.trim() != mockBody,
            )
        }
        evidence("all five mocks passed through while disabled")
        DeviceConfigStore(appContext).save(config)
    }

    @Test
    fun vpn15StopsTheVpn() = runBlocking {
        VpnController.stop(appContext)
        check(withTimeoutOrNull(12_000) { VpnController.state.first { it == VpnState.Stopped } } != null) {
            "Expected VPN Stopped; last state: ${VpnController.state.value}"
        }
        evidence("VPN Stopped")
    }

    private suspend fun running(): VpnState.Running = withTimeoutOrNull(30_000) {
        when (val state = VpnController.state.first { it is VpnState.Running || it is VpnState.Failed }) {
            is VpnState.Running -> state
            is VpnState.Failed -> error(state.message)
            else -> error("Unexpected VPN state $state")
        }
    } ?: error("Expected VPN Running; last state: ${VpnController.state.value}")

    private fun readMockAsset(name: String): String? = listOf("mock/$name", name).firstNotNullOfOrNull { path ->
        try {
            appContext.assets.open(path).bufferedReader().use { it.readText() }
        } catch (failure: IOException) {
            null
        }
    }

    private companion object {
        const val STATUS_PATH = "/edeb7378-8a9a-4d61-9ab3-569b84d9d37b/status"
        const val QUERY_PATH = "/mdm/dev/queryApplicationByConditionV7"
        val MOCKS = listOf(
            "/mdm/teaManage/getTeaManageData" to "teamanage.json",
            "/mdm/getUserStrategyListV4" to "user.json",
            "/mdm/getDevStrategyListV4" to "dev.json",
            "/mdm/site/getLatestWOBSiteListV6" to "wob.json",
            "/mdm/site/getAppSiteV1" to "appsite.json",
        )
    }
}
