package app.tekit.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SharedPrimaryPreferencesTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun `sharing reads the latest saved values`() {
        val file = temp.root.resolve(AppStateStore.FILE_NAME)
        val store = AppStateStore(file)
        store.loadOrSeed(AppState(config = AppConfig(autoActivation = false), vpnWanted = true))
        assertEquals(SharedPrimaryPreferences(false, true), readSavedPrimaryPreferences(file))

        store.update { it.copy(config = it.config.copy(usbDebugging = true)) }
        assertEquals(SharedPrimaryPreferences(false, true), readSavedPrimaryPreferences(file))

        store.update { it.copy(config = it.config.copy(autoActivation = true)) }
        assertEquals(SharedPrimaryPreferences(true, true), readSavedPrimaryPreferences(file))

        store.update { it.copy(vpnWanted = false) }
        assertEquals(SharedPrimaryPreferences(true, false), readSavedPrimaryPreferences(file))
    }

    @Test
    fun `missing malformed and incomplete records produce no shared preferences`() {
        val file = temp.root.resolve(AppStateStore.FILE_NAME)
        assertNull(readSavedPrimaryPreferences(file))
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
            assertNull(readSavedPrimaryPreferences(file))
            assertEquals(text, file.readText())
        }
    }

    @Test
    fun `unreadable record produces no shared preferences and stays in place`() {
        val path = temp.newFolder(AppStateStore.FILE_NAME)

        assertNull(readSavedPrimaryPreferences(path))
        assertTrue(path.isDirectory)
    }
}
