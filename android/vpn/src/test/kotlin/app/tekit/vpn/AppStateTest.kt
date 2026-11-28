package app.tekit.vpn

import app.tekit.protocol.AppConfig
import app.tekit.protocol.MockToggles
import app.tekit.protocol.WireJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
}
