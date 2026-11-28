package app.tekit.vpn

import app.tekit.protocol.AppConfig
import app.tekit.protocol.MockToggles
import app.tekit.protocol.WireJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class AppStateTest {
    @Test
    fun `config and managed apps round trip through one strict record`() {
        val state = AppState(
            config = AppConfig(catalogs = listOf("http://192.168.1.2:8080/"), mocks = MockToggles()),
            managedApps = listOf("com.example.a", "com.example.b"),
        )
        val text = WireJson.json.encodeToString(AppState.serializer(), state)
        assertEquals(state, WireJson.json.decodeFromString(AppState.serializer(), text))
    }

    @Test
    fun `config can be absent while managed apps exist`() {
        val state = AppState(config = null, managedApps = listOf("com.example.a"))
        val text = WireJson.json.encodeToString(AppState.serializer(), state)
        val decoded = WireJson.json.decodeFromString(AppState.serializer(), text)
        assertNull(decoded.config)
        assertEquals(listOf("com.example.a"), decoded.managedApps)
    }

    @Test
    fun `split 0_16_15 files merge into one state`() {
        val device = """{"catalogs":["http://10.0.0.2/"],"mocks":{"teaManage":false,"userStrategy":true,""" +
            """"devStrategy":true,"wobSite":true,"appSite":true}}"""
        val subscriptions = """{"version":1,"packages":["com.b","com.a",""]}"""
        val state = AppStateCodec.mergeSplitFiles(device, subscriptions)
        assertEquals(listOf("http://10.0.0.2/"), state.config?.catalogs)
        assertEquals(false, state.config?.mocks?.teaManage)
        assertEquals(listOf("com.a", "com.b"), state.managedApps)
    }

    @Test
    fun `a missing split file leaves its half empty`() {
        val state = AppStateCodec.mergeSplitFiles(null, """{"version":1,"packages":["com.a"]}""")
        assertNull(state.config)
        assertEquals(listOf("com.a"), state.managedApps)
    }

    @Test
    fun `a corrupt split file is reported instead of dropped`() {
        assertThrows(IllegalStateException::class.java) {
            AppStateCodec.mergeSplitFiles("""{"catalogs":[],"unknown":1}""", null)
        }
    }
}
