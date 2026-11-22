package app.tekit.protocol

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SystemUpdateWindowTest {
    @Test
    fun `state round trips through the strict wire json`() {
        val state = SystemUpdateWindowState(active = true, expiresAt = 1_700_000_000_000)
        val text = WireJson.json.encodeToString(SystemUpdateWindowState.serializer(), state)
        assertEquals(state, WireJson.json.decodeFromString(SystemUpdateWindowState.serializer(), text))
    }

    @Test
    fun `inactive state keeps an explicit null expiry`() {
        val text = WireJson.json.encodeToString(
            SystemUpdateWindowState.serializer(),
            SystemUpdateWindowState(active = false, expiresAt = null),
        )
        assertEquals("""{"active":false,"expiresAt":null}""", text)
    }

    @Test
    fun `every state field is required`() {
        assertThrows(SerializationException::class.java) {
            WireJson.json.decodeFromString(SystemUpdateWindowState.serializer(), """{"active":true}""")
        }
    }

    @Test
    fun `unknown state fields are rejected`() {
        assertThrows(SerializationException::class.java) {
            WireJson.json.decodeFromString(
                SystemUpdateWindowState.serializer(),
                """{"active":true,"expiresAt":1,"extra":2}""",
            )
        }
    }

    @Test
    fun `window methods carry a boolean request and a state result`() {
        val params = encodeJson(Methods.EngSetSystemUpdateWindow.params, true)
        assertEquals(JsonPrimitive(true), params)

        val state = SystemUpdateWindowState(active = true, expiresAt = 42)
        val result = encodeJson(Methods.EngGetSystemUpdateWindow.result, state)
        assertEquals(state, Methods.EngGetSystemUpdateWindow.decodeResult(result))
        assertEquals("eng.setSystemUpdateWindow", Methods.EngSetSystemUpdateWindow.name)
        assertEquals("eng.getSystemUpdateWindow", Methods.EngGetSystemUpdateWindow.name)
    }
}
