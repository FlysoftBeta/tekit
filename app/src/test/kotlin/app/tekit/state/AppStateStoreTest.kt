package app.tekit.state

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AppStateStoreTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun missingFileLoadsDefaultsWithoutWriting() {
        val file = stateFile()

        assertEquals(AppState(), AppStateStore(file).load())
        assertFalse(file.exists())
    }

    @Test
    fun existsReportsWhetherTheRecordWasWritten() {
        val file = stateFile()
        val store = AppStateStore(file)

        assertFalse(store.exists())

        store.save(AppState())

        assertTrue(store.exists())
    }

    @Test
    fun updatePersistsAndReturnsTheNewState() {
        val file = stateFile()
        val store = AppStateStore(file)

        val updated = store.update { it.copy(config = it.config.copy(usbDebugging = true)) }

        assertTrue(updated.config.usbDebugging)
        assertEquals(updated, store.load())
        assertEquals(updated, AppStateStore(file).load())
        assertFalse(File(temp.root, "app-state.json.tmp").exists())
        assertEquals(listOf("app-state.json"), temp.root.list()!!.toList())
    }

    @Test
    fun corruptFileMovesToBackupAndLoadsDefaults() {
        val file = stateFile()
        file.writeText("{ this is not json")

        val state = AppStateStore(file).load()

        assertEquals(AppState(), state)
        assertFalse(file.exists())
        val backup = backupFiles().single()
        assertTrue(backup.name.startsWith("app-state.json.corrupt-"))
        assertEquals("{ this is not json", backup.readText())
    }

    @Test
    fun recordWithoutUpgradeIsQuarantinedAndSeededWithDefaults() {
        val file = stateFile()
        val original = """{"version":2,"vpnWanted":false}"""
        file.writeText(original)
        val initial = AppState(companionSetupIntent = CompanionSetupIntent.PENDING)

        val state = AppStateStore(file).loadOrSeed(initial)

        assertEquals(AppState(), state)
        assertEquals(state, AppStateCodec.decode(file.readText()))
        val backup = backupFiles().single()
        assertTrue(backup.name.startsWith("app-state.json.corrupt-"))
        assertEquals(original, backup.readText())
    }

    @Test
    fun newerVersionIsPreservedAndLoadsDefaults() {
        val file = stateFile()
        val record = Json.parseToJsonElement(AppStateCodec.encode(AppState())).jsonObject
        val newer = JsonObject(record + ("version" to JsonPrimitive(4)))
        file.writeText(newer.toString())

        val state = AppStateStore(file).load()

        assertEquals(AppState(), state)
        assertFalse(file.exists())
        val backup = backupFiles().single()
        assertTrue(backup.name.startsWith("app-state.json.corrupt-"))
        assertEquals(4, AppStateCodec.versionOf(backup.readText()))
    }

    @Test
    fun loadOrSeedWritesTheMissingRecord() {
        val file = stateFile()
        val store = AppStateStore(file)
        val state = AppState(companionSetupIntent = CompanionSetupIntent.PENDING)

        val seeded = store.loadOrSeed(state)

        assertEquals(state, seeded)
        assertTrue(file.exists())
        assertEquals(state, AppStateStore(file).load())
    }

    @Test
    fun loadOrSeedLeavesAnExistingRecord() {
        val file = stateFile()
        val store = AppStateStore(file)
        store.save(AppState(companionSetupIntent = CompanionSetupIntent.MANUAL_ONLY))

        val seeded =
            store.loadOrSeed(AppState(companionSetupIntent = CompanionSetupIntent.PENDING))

        assertEquals(CompanionSetupIntent.MANUAL_ONLY, seeded.companionSetupIntent)
        assertEquals(CompanionSetupIntent.MANUAL_ONLY, AppStateStore(file).load().companionSetupIntent)
    }

    @Test
    fun loadOrSeedWritesTheDefaultAfterQuarantine() {
        val file = stateFile()
        file.writeText("{ this is not json")
        val store = AppStateStore(file)

        val state = store.loadOrSeed(AppState(companionSetupIntent = CompanionSetupIntent.PENDING))

        assertEquals(CompanionSetupIntent.DONE, state.companionSetupIntent)
        assertTrue(file.exists())
        assertEquals(CompanionSetupIntent.DONE, store.load().companionSetupIntent)
        val backup = backupFiles().single()
        assertTrue(backup.name.startsWith("app-state.json.corrupt-"))
        assertEquals("{ this is not json", backup.readText())
    }

    private fun stateFile(): File = File(temp.root, "app-state.json")

    private fun backupFiles(): List<File> =
        File(temp.root, "backup").listFiles()?.toList().orEmpty()
}
