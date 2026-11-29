package app.tekit.e2e

import android.content.Intent
import app.tekit.MainActivity
import app.tekit.protocol.AppConfig
import app.tekit.protocol.Endpoints
import app.tekit.protocol.MockToggles
import app.tekit.protocol.PassthroughRequest
import app.tekit.protocol.WireJson
import app.tekit.vpn.AppStateStore
import app.tekit.vpn.NetworkPassthrough
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnState
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runners.MethodSorters

/**
 * Device-side network module: the VPN starts without any catalog, the MITM answers the network
 * status check, the app-list query is rejected without being recorded, the five mocks follow the
 * App's toggles, and the in-process passthrough listener falls back to a direct origin request
 * when no boot network exists.
 */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class VpnTest {
    @Test
    fun vpn10ConfiguresTheProductWithoutCatalogs() = runBlocking {
        val config = AppConfig(
            catalogs = emptyList(),
            mocks = MockToggles(),
        )
        AppStateStore(appContext).update { it.copy(config = config) }
        assertEquals(emptyList<String>(), AppStateStore(appContext).read()?.config?.catalogs)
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
    fun vpn13ApplicationQueryIsRejected() = runBlocking {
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
        evidence("V7 rejected with 403")
    }

    @Test
    fun vpn14MocksFollowTheAppToggles() = runBlocking {
        val live = running()
        val config = checkNotNull(AppStateStore(appContext).read()?.config) { "device config is missing" }
        for ((path, asset) in MOCKS) {
            val expected = readMockAsset(asset)
            val response = withContext(Dispatchers.IO) {
                probeMitm(live.mitmPort, "api.changyan.com", method = "POST", path = path)
            }
            assertEquals(200, response.status)
            assertEquals("mock $asset must answer $path", expected.trim(), response.body.trim())
        }
        evidence("all five mocks answered while enabled")

        AppStateStore(appContext).update { it.copy(config = config.copy(mocks = MockToggles(false, false, false, false, false))) }
        for ((path, asset) in MOCKS) {
            val mockBody = readMockAsset(asset).trim()
            val response = withContext(Dispatchers.IO) {
                probeMitm(live.mitmPort, "api.changyan.com", method = "POST", path = path)
            }
            assertTrue(
                "disabled mock $path must pass through instead of answering the mock",
                response.status != 200 || response.body.trim() != mockBody,
            )
        }
        evidence("all five mocks passed through while disabled")
        AppStateStore(appContext).update { it.copy(config = config) }
        Unit
    }

    @Test
    fun vpn15StopsTheVpn() = runBlocking {
        VpnController.stop(appContext)
        check(withTimeoutOrNull(12_000) { VpnController.state.first { it == VpnState.Stopped } } != null) {
            "Expected VPN Stopped; last state: ${VpnController.state.value}"
        }
        evidence("VPN Stopped")
    }

    /**
     * The in-process passthrough listener is independent of the VPN. The emulator has no boot
     * network, so the listener must fall back to a direct origin request; the target below refuses
     * the connection, which surfaces as the listener's 502 instead of a direct-connection success.
     */
    @Test
    fun vpn16LocalPassthroughFallsBackToDirectOrigin() = runBlocking {
        val endpoint = NetworkPassthrough.ensureEndpoint()
        val frame = PassthroughRequest(
            id = 7,
            method = "GET",
            url = "https://127.0.0.1:1/tekit-e2e",
            headers = emptyList(),
            bodyBase64 = null,
        )
        val body = WireJson.json.encodeToString(PassthroughRequest.serializer(), frame)
        val client = OkHttpClient.Builder().callTimeout(30, TimeUnit.SECONDS).build()
        val code = withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url("http://127.0.0.1:${endpoint.port}${Endpoints.PASSTHROUGH_PATH}")
                .header(Endpoints.PASSTHROUGH_TOKEN_HEADER, endpoint.token)
                .post(body.toRequestBody("application/json".toMediaType()))
                .build()
            client.newCall(request).execute().use { it.code }
        }
        assertEquals(502, code)
        evidence("local passthrough listener fell back to the direct origin path and reported 502")
    }

    private suspend fun running(): VpnState.Running = withTimeoutOrNull(30_000) {
        when (val state = VpnController.state.first { it is VpnState.Running || it is VpnState.Failed }) {
            is VpnState.Running -> state
            is VpnState.Failed -> error(state.message)
            else -> error("Unexpected VPN state $state")
        }
    } ?: error("Expected VPN Running; last state: ${VpnController.state.value}")

    private fun readMockAsset(name: String): String = appContext.assets.open(name).bufferedReader().use { it.readText() }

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
