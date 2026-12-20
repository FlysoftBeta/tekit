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
    fun `missing record produces no shared preferences and stays absent`() {
        val file = temp.root.resolve(AppStateStore.FILE_NAME)
        assertNull(readSavedPrimaryPreferences(file))
        assertFalse(file.exists())
    }

    @Test
    fun `unreadable record produces no shared preferences and stays in place`() {
        val path = temp.newFolder(AppStateStore.FILE_NAME)

        assertNull(readSavedPrimaryPreferences(path))
        assertTrue(path.isDirectory)
    }
}
