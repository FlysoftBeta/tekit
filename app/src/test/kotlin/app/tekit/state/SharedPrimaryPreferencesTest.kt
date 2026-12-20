package app.tekit.state

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SharedPrimaryPreferencesTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun `sharing reads both values from the persisted record`() {
        val store = AppStateStore(File(temp.root, "app-state.json"))
        store.loadOrSeed(AppState(config = AppConfig(autoActivation = false), vpnWanted = true))
        assertEquals(SharedPrimaryPreferences(false, true), store.readSharedPreferences())
        store.update { it.copy(config = it.config.copy(autoActivation = true), vpnWanted = false) }
        assertEquals(SharedPrimaryPreferences(true, false), store.readSharedPreferences())
    }

    @Test
    fun `missing malformed and incomplete records produce no shared preferences`() {
        val file = File(temp.root, "app-state.json")
        val store = AppStateStore(file)
        assertNull(store.readSharedPreferences())
        assertFalse(file.exists())

        for (text in listOf(
            "{",
            """{"version":3,"config":{},"vpnWanted":true}""",
            """{"version":3,"config":{"autoActivation":false}}""",
            """{"version":3,"config":{"autoActivation":"false"},"vpnWanted":true}""",
            """{"version":3,"config":{"autoActivation":false},"vpnWanted":null}""",
            """{"version":3,"config":{"autoActivation":false},"vpnWanted":true,"unknown":true}""",
            """{"version":4,"config":{"autoActivation":false},"vpnWanted":true}""",
        )) {
            file.writeText(text)
            assertNull(store.readSharedPreferences())
            assertEquals(text, file.readText())
        }
    }
}
