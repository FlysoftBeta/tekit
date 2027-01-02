package app.tekit.state

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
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
        val quarantined = mutableListOf<Pair<String, Int?>>()
        file.writeText("{ this is not json")

        val state = AppStateStore(file, onQuarantined = { name, version ->
            quarantined += name to version
        }).load()

        assertEquals(AppState(), state)
        assertFalse(file.exists())
        val backup = backupFiles().single()
        assertTrue(backup.name.startsWith("app-state.json.corrupt-"))
        assertEquals("{ this is not json", backup.readText())
        assertEquals(listOf(backup.name to null), quarantined)
    }

    @Test
    fun newerVersionIsPreservedAndLoadsDefaults() {
        val file = stateFile()
        val record = Json.parseToJsonElement(AppStateCodec.encode(AppState())).jsonObject
        val newerVersion = AppStateCodec.CURRENT_VERSION + 1
        val newer = JsonObject(record + ("version" to JsonPrimitive(newerVersion)))
        file.writeText(newer.toString())

        val state = AppStateStore(file).load()

        assertEquals(AppState(), state)
        assertFalse(file.exists())
        val backup = backupFiles().single()
        assertTrue(backup.name.startsWith("app-state.json.corrupt-"))
        assertEquals(newerVersion, AppStateCodec.versionOf(backup.readText()))
    }

    @Test
    fun theVersionFiveReviewListStaysInTheBackup() {
        val file = stateFile()
        val original = """{"version":5,"managedApps":["com.example.managed"],"appListBlocklist":["com.example.review"]}"""
        file.writeText(original)

        val state = AppStateStore(file).load()

        assertEquals(AppState(managedApps = listOf("com.example.managed")), state)
        assertEquals(state, AppStateCodec.decode(file.readText()))
        val backup = backupFiles().single()
        assertEquals("app-state.json.v5", backup.name)
        assertEquals(original, backup.readText())
    }

    @Test
    fun upgradeFailureLeavesOriginalAvailableForRetry() {
        val file = stateFile()
        val original = """{"version":4,"vpnWanted":false}"""
        file.writeText(original)
        assertTrue(File(temp.root, "app-state.json.tmp").mkdir())
        val store = AppStateStore(file)

        assertThrows(IllegalStateException::class.java) { store.load() }
        assertEquals(original, file.readText())
        assertEquals(original, backupFiles().single().readText())

        assertEquals(AppState(), store.load())
        assertEquals(AppStateCodec.CURRENT_VERSION, AppStateCodec.versionOf(file.readText()))
        assertEquals(2, backupFiles().size)
    }

    private fun stateFile(): File = File(temp.root, "app-state.json")

    private fun backupFiles(): List<File> =
        File(temp.root, "backup").listFiles()?.toList().orEmpty()
}
