package app.tekit.state

import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

        assertFalse(file.exists())
        val loaded = store.loadOrSeed(initial)
        assertEquals(initial, loaded.state)
        assertTrue(loaded.created)
        assertEquals(initial, AppStateCodec.decode(file.readText()))
    }

    @Test
    fun loadOrSeedPreservesAnExistingRecord() {
        val file = stateFile()
        val saved = AppState(companionSetupIntent = CompanionSetupIntent.MANUAL_ONLY, vpnWanted = false)
        val original = AppStateCodec.encode(saved) + "\n"
        file.writeText(original)

        val loaded = AppStateStore(file).loadOrSeed(AppState())
        assertEquals(saved, loaded.state)
        assertFalse(loaded.created)
        assertEquals(original, file.readText())
    }

    @Test
    fun updatePersistsAndReturnsTheNewState() {
        val file = stateFile()
        val store = AppStateStore(file)
        val initial = store.loadOrSeed(AppState(vpnWanted = false)).state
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
    fun invalidRecordsFailToLoadUpdateOrShareAndRemainInPlace() {
        val invalidRecords = mapOf(
            "malformed JSON" to "{",
            "missing upgrade" to """{"version":2,"config":{"autoActivation":false},"vpnWanted":true}""",
            "newer schema" to """{"version":4,"config":{"autoActivation":false},"vpnWanted":true}""",
            "missing config" to """{"version":3,"vpnWanted":true}""",
            "missing autoActivation" to """{"version":3,"config":{},"vpnWanted":true}""",
            "missing vpnWanted" to """{"version":3,"config":{"autoActivation":false}}""",
            "quoted autoActivation" to """{"version":3,"config":{"autoActivation":"false"},"vpnWanted":true}""",
            "quoted vpnWanted" to """{"version":3,"config":{"autoActivation":false},"vpnWanted":"true"}""",
            "numeric autoActivation" to """{"version":3,"config":{"autoActivation":1},"vpnWanted":true}""",
            "null vpnWanted" to """{"version":3,"config":{"autoActivation":false},"vpnWanted":null}""",
            "unknown field" to """{"version":3,"config":{"autoActivation":false},"vpnWanted":true,"unknown":true}""",
            "unknown enum value" to
                """{"version":3,"config":{"autoActivation":false},"vpnWanted":true,"companionSetupIntent":"UNKNOWN"}""",
        )

        for ((reason, original) in invalidRecords) {
            assertInvalidRecord(reason, original.encodeToByteArray())
        }
    }

    @Test
    fun malformedUtf8FailsToLoadUpdateOrShareAndRemainsInPlace() {
        val text = """{"version":3,"config":{"autoActivation":false},"vpnWanted":true,"logFilter":{"keywords":["?"]}}"""
        val original = text.encodeToByteArray()
        original[original.indexOf('?'.code.toByte())] = 0x80.toByte()

        assertInvalidRecord("invalid UTF-8", original)
    }

    @Test
    fun loadOrSeedPreservesThePathOnReadFailure() {
        val path = temp.newFolder(AppStateStore.FILE_NAME)

        assertThrows(IllegalStateException::class.java) { AppStateStore(path).loadOrSeed(AppState()) }

        assertTrue(path.isDirectory)
    }

    private fun assertInvalidRecord(reason: String, original: ByteArray) {
        val file = stateFile()
        val store = AppStateStore(file)
        file.writeBytes(original)

        assertThrows(reason, IllegalStateException::class.java) { store.loadOrSeed(AppState()) }
        assertArrayEquals(reason, original, file.readBytes())
        assertThrows(reason, IllegalStateException::class.java) {
            store.update { throw AssertionError("update block called for $reason") }
        }
        assertArrayEquals(reason, original, file.readBytes())
        assertNull(reason, readSavedPrimaryPreferences(file))
        assertArrayEquals(reason, original, file.readBytes())
        assertEquals(reason, listOf(file.name), temp.root.list()?.toList())
    }

    private fun stateFile(): File = temp.root.resolve(AppStateStore.FILE_NAME)
}
