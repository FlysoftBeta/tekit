package app.tekit.state

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AppStateStoreTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun loadOrSeedWritesTheMissingRecord() {
        val file = stateFile()
        val store = AppStateStore(file)
        val initial = AppState(companionSetupIntent = CompanionSetupIntent.PENDING)

        assertFalse(store.exists())
        assertEquals(initial, store.loadOrSeed(initial))
        assertTrue(store.exists())
        assertEquals(initial, AppStateCodec.decode(file.readText()))
    }

    @Test
    fun loadOrSeedPreservesAnExistingRecord() {
        val file = stateFile()
        val saved = AppState(companionSetupIntent = CompanionSetupIntent.MANUAL_ONLY, vpnWanted = false)
        val original = AppStateCodec.encode(saved) + "\n"
        file.writeText(original)

        assertEquals(saved, AppStateStore(file).loadOrSeed(AppState()))
        assertEquals(original, file.readText())
    }

    @Test
    fun updatePersistsAndReturnsTheNewState() {
        val file = stateFile()
        val store = AppStateStore(file)
        val initial = store.loadOrSeed(AppState(vpnWanted = false))
        val next = initial.copy(config = initial.config.copy(usbDebugging = true))

        assertEquals(next, store.update { it.copy(config = it.config.copy(usbDebugging = true)) })
        assertEquals(next, AppStateCodec.decode(file.readText()))
        assertEquals(listOf(file.name), temp.root.list()?.toList())
    }

    @Test
    fun updateRequiresAnExistingRecord() {
        val file = stateFile()
        val store = AppStateStore(file)

        assertThrows(IllegalStateException::class.java) {
            store.update { throw AssertionError("update block called without a record") }
        }
        assertFalse(file.exists())
    }

    @Test
    fun invalidRecordsFailToLoadOrUpdateAndRemainInPlace() {
        val file = stateFile()
        val store = AppStateStore(file)
        val invalidRecords = mapOf(
            "malformed JSON" to "{",
            "missing upgrade" to """{"version":2,"vpnWanted":false}""",
            "newer schema" to """{"version":4,"vpnWanted":false}""",
            "unknown enum value" to """{"version":3,"companionSetupIntent":"UNKNOWN"}""",
        )

        for ((reason, original) in invalidRecords) {
            file.writeText(original)

            assertThrows(reason, IllegalStateException::class.java) { store.loadOrSeed(AppState()) }
            assertEquals(reason, original, file.readText())
            assertThrows(reason, IllegalStateException::class.java) {
                store.update { throw AssertionError("update block called for $reason") }
            }
            assertEquals(reason, original, file.readText())
            assertEquals(reason, listOf(file.name), temp.root.list()?.toList())
        }
    }

    @Test
    fun loadOrSeedPreservesThePathOnReadFailure() {
        val path = temp.newFolder(AppStateStore.FILE_NAME)

        assertThrows(IllegalStateException::class.java) { AppStateStore(path).loadOrSeed(AppState()) }

        assertTrue(path.isDirectory)
    }

    private fun stateFile(): File = temp.root.resolve(AppStateStore.FILE_NAME)
}
