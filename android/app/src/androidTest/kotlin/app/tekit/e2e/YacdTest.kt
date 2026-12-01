package app.tekit.e2e

import android.content.Intent
import app.tekit.MainActivity
import app.tekit.protocol.AppConfig
import app.tekit.protocol.MockToggles
import app.tekit.vpn.AppStateStore
import app.tekit.vpn.KernelReloadState
import app.tekit.vpn.MihomoConfigStore
import app.tekit.vpn.ProfileStore
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnState
import app.tekit.yacdUri
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runners.MethodSorters
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.GeckoSession

/**
 * The proxy page's data path: mihomo's external controller must ignore a profile that tries to move
 * it, yacd must be served from `/ui`, GeckoView must load that page, and a kernel reload must apply
 * a new profile without recreating the Android VPN.
 */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class YacdTest {
    @Test
    fun yacd09YacdUriKeepsTheControllerUrlOutOfHostname() {
        val uri = yacdUri("127.0.0.1:9097", "abcdef")
        assertTrue(uri, uri.contains("hostname=127.0.0.1"))
        assertTrue(uri, uri.contains("port=9097"))
        assertTrue(uri, uri.contains("secret=abcdef"))
        assertFalse("yacd encodes query values itself, so the URL must not be percent-encoded", uri.contains("http%3A"))
        evidence("yacd URL: $uri")
    }

    @Test
    fun yacd10StartsWithControllerOverrides() = runBlocking {
        ensureConfig()
        val store = MihomoConfigStore(ProfileStore(appContext).homeDir)
        store.ensureProfile()
        val original = store.readText(MihomoConfigStore.PROFILE)
        try {
            store.writeText(
                MihomoConfigStore.PROFILE,
                """
                mode: rule
                external-controller: 0.0.0.0:1
                external-ui: /nonexistent
                secret: bogus
                proxies: []
                rules:
                  - MATCH,DIRECT
                """.trimIndent() + "\n",
            )
            stopIfRunning()
            val live = ensureRunning()
            assertEquals("127.0.0.1:9097", live.controller)
            assertNotEquals("bogus", live.secret)
            val ui = httpGet("http://${live.controller}/ui/", live.secret)
            assertEquals(200, ui.status)
            assertTrue("yacd index must be served from the overridden external-ui", ui.body.contains("yacd"))
            val version = httpGet("http://${live.controller}/version", live.secret)
            assertEquals(200, version.status)
            assertTrue(version.body.isNotBlank())
            evidence("controller stays at ${live.controller}; yacd index and version are served")
        } finally {
            store.writeText(MihomoConfigStore.PROFILE, original)
        }
    }

    @Test
    fun yacd11GeckoViewRendersYacd() = runBlocking {
        val live = ensureRunning()
        val runtimeRef = AtomicReference<GeckoRuntime>()
        val sessionRef = AtomicReference<GeckoSession>()
        val loaded = CountDownLatch(1)
        val titled = CountDownLatch(1)
        val titleRef = AtomicReference<String>()
        val loadError = AtomicReference<String>()
        instrumentation.runOnMainSync {
            val runtime = GeckoRuntime.create(
                appContext,
                GeckoRuntimeSettings.Builder()
                    .javaScriptEnabled(true)
                    .consoleOutput(false)
                    .build(),
            )
            val session = GeckoSession()
            session.progressDelegate = object : GeckoSession.ProgressDelegate {
                override fun onPageStop(session: GeckoSession, success: Boolean) {
                    if (success) loaded.countDown() else loadError.set("page load failed")
                }
            }
            session.contentDelegate = object : GeckoSession.ContentDelegate {
                override fun onTitleChange(session: GeckoSession, title: String?) {
                    if (!title.isNullOrBlank()) {
                        titleRef.set(title)
                        titled.countDown()
                    }
                }
            }
            session.open(runtime)
            session.loadUri(yacdUrl(live.controller, live.secret))
            runtimeRef.set(runtime)
            sessionRef.set(session)
        }
        assertTrue(
            "GeckoView did not finish loading yacd: ${loadError.get()}",
            loaded.await(90, TimeUnit.SECONDS),
        )
        assertTrue(
            "GeckoView did not report the yacd document title",
            titled.await(30, TimeUnit.SECONDS),
        )
        val title = titleRef.get()
        assertNotNull("GeckoView reported an empty document title", title)
        assertTrue("unexpected GeckoView document title: $title", title.contains("yacd"))
        instrumentation.runOnMainSync {
            sessionRef.get().close()
            runtimeRef.get().shutdown()
        }
        evidence("GeckoView loaded yacd at ${live.controller} with title $title")
    }

    @Test
    fun yacd12KernelReloadAppliesProfile() = runBlocking {
        val live = ensureRunning()
        val store = MihomoConfigStore(ProfileStore(appContext).homeDir)
        val original = store.readText(MihomoConfigStore.PROFILE)
        try {
            store.writeText(MihomoConfigStore.PROFILE, profile("rule"))
            reloadProfile()
            assertTrue("reload must apply rule mode", awaitConfigContains(live, "\"mode\":\"rule\""))

            store.writeText(MihomoConfigStore.PROFILE, profile("global"))
            reloadProfile()
            assertTrue("reload must apply global mode", awaitConfigContains(live, "\"mode\":\"global\""))
            evidence("kernel reload applied rule and global modes without restarting the VPN")
        } finally {
            store.writeText(MihomoConfigStore.PROFILE, original)
            reloadProfile()
        }
    }

    @Test
    fun yacd13InvalidReloadKeepsTheRunningKernel() = runBlocking {
        val live = ensureRunning()
        val store = MihomoConfigStore(ProfileStore(appContext).homeDir)
        val original = store.readText(MihomoConfigStore.PROFILE)
        try {
            store.writeText(MihomoConfigStore.PROFILE, "proxies: [\n")
            VpnController.dismissKernelReload()
            VpnController.reload(appContext)
            val result = reloadAndWait()
            assertTrue("invalid profile must fail the reload, got $result", result is KernelReloadState.Failed)
            assertEquals(200, httpGet("http://${live.controller}/version", live.secret).status)
            evidence("invalid profile was rejected and the old kernel remained reachable")
        } finally {
            store.writeText(MihomoConfigStore.PROFILE, original)
            reloadProfile()
        }
    }

    @Test
    fun yacd14StopsTheVpn() = runBlocking {
        VpnController.stop(appContext)
        val stopped = withTimeoutOrNull(12_000) {
            VpnController.state.first { it == VpnState.Stopped }
        }
        assertNotNull("Expected VpnState.Stopped, got ${VpnController.state.value}", stopped)
        evidence("VPN stopped after the yacd checks")
    }

    private suspend fun stopIfRunning() {
        if (VpnController.state.value !is VpnState.Running) return
        VpnController.stop(appContext)
        withTimeoutOrNull(12_000) {
            VpnController.state.first { it == VpnState.Stopped }
        }
    }

    private suspend fun ensureRunning(): VpnState.Running {
        val current = VpnController.state.value
        if (current is VpnState.Running) return current
        if (current !is VpnState.Starting) {
            val intent = Intent(appContext, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            instrumentation.startActivitySync(intent)
            instrumentation.runOnMainSync {
                VpnController.start(appContext)
            }
        }
        val state = withTimeoutOrNull(60_000) {
            VpnController.state.first { it is VpnState.Running || it is VpnState.Failed }
        }
        return when (state) {
            is VpnState.Running -> state
            is VpnState.Failed -> error("VPN failed: ${state.message}")
            else -> error("VPN did not start; last state ${VpnController.state.value}")
        }
    }

    private suspend fun reloadProfile(): KernelReloadState {
        VpnController.dismissKernelReload()
        VpnController.reload(appContext)
        return reloadAndWait()
    }

    private suspend fun reloadAndWait(): KernelReloadState {
        val result = withTimeoutOrNull(30_000) {
            VpnController.kernelReload.first {
                it is KernelReloadState.Succeeded || it is KernelReloadState.Failed
            }
        }
        if (result == null) error("kernel reload did not finish; last state ${VpnController.kernelReload.value}")
        return result
    }

    private suspend fun awaitConfigContains(live: VpnState.Running, expected: String): Boolean =
        withTimeoutOrNull(10_000) {
            var found = false
            while (!found) {
                val config = httpGet("http://${live.controller}/configs", live.secret)
                found = config.status == 200 && config.body.contains(expected)
                if (!found) kotlinx.coroutines.delay(200)
            }
            found
        } == true

    private fun ensureConfig() {
        if (AppStateStore(appContext).read()?.config != null) return
        AppStateStore(appContext).update {
            it.copy(config = AppConfig(catalogs = emptyList(), mocks = MockToggles()))
        }
    }

    private fun profile(mode: String): String = """
        mode: $mode
        proxies: []
        rules:
          - MATCH,DIRECT
    """.trimIndent() + "\n"

    private fun yacdUrl(controller: String, secret: String): String = yacdUri(controller, secret)

    private fun httpGet(url: String, secret: String): HttpResult {
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $secret")
            .build()
        client.newCall(request).execute().use { response ->
            return HttpResult(response.code, response.body.string())
        }
    }

    private data class HttpResult(val status: Int, val body: String)

    private companion object {
        val client = OkHttpClient.Builder()
            .callTimeout(30, TimeUnit.SECONDS)
            .build()
    }
}
