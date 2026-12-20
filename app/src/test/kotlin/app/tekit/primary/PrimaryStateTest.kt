package app.tekit.primary

import app.tekit.state.AppConfig
import app.tekit.state.AppState
import app.tekit.state.AppStateStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PrimaryStateTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun startupPublishesSavedStateBeforeReportingLoaded() {
        runBlocking {
            val saved = AppState(vpnWanted = false)
            val store = AppStateStore(temp.root.resolve("app-state.json"))
            store.loadOrSeed(saved)
            var published = AppState()
            lateinit var record: PrimaryState
            record = PrimaryState(
                store = store,
                scope = this,
                readPublished = { published },
                publish = { next, _ ->
                    assertFalse(record.loaded)
                    published = next
                },
                reportError = { error(it) },
            )

            record.start { assertTrue(it) }
            record.awaitLoad()

            assertTrue(record.loaded)
            assertEquals(saved, record.state)
            assertFalse(record.saveInstallerConfigIfEligible { error("existing state accepts no installer config") })
        }
    }

    @Test
    fun startupReportsAnUnreadableRecordWithoutPublishing() = runBlocking {
        val file = temp.root.resolve(AppStateStore.FILE_NAME)
        val original = "{"
        file.writeText(original)
        val errors = mutableListOf<String>()
        val record = PrimaryState(
            store = AppStateStore(file),
            scope = this,
            readPublished = { AppState() },
            publish = { _, _ -> error("unreadable record was published") },
            reportError = { errors.add(it) },
        )

        record.start { assertFalse(it) }
        record.awaitLoad()

        assertFalse(record.loaded)
        assertTrue(errors.single().contains("app-state.json"))
        assertEquals(original, file.readText())
    }

    @Test
    fun failedInstallerSaveLeavesTheRecordEligibleForOneSuccessfulRetry() = runBlocking {
        val file = temp.root.resolve(AppStateStore.FILE_NAME)
        val store = AppStateStore(file)
        val published = mutableListOf<AppState>()
        val record = PrimaryState(
            store = store,
            scope = this,
            readPublished = { published.last() },
            publish = { next, _ -> published.add(next) },
            reportError = { error(it) },
        )
        record.start { assertTrue(it) }
        record.awaitLoad()
        val initial = published.single()
        val original = file.readText()
        val config = AppConfig(usbDebugging = true)

        // A directory at the sibling temp-file path prevents the actual store write.
        val blockedWrite = temp.newFolder("${file.name}.tmp")
        val blocker = blockedWrite.resolve("blocker").apply { writeText("occupied") }
        val failure = assertThrows(IllegalStateException::class.java) {
            record.saveInstallerConfigIfEligible { config }
        }
        assertTrue(failure.message.orEmpty().contains("cannot write app state"))
        assertEquals(original, file.readText())
        assertEquals(listOf(initial), published)

        assertTrue(blocker.delete())
        assertTrue(blockedWrite.delete())
        assertTrue(record.saveInstallerConfigIfEligible { config })
        assertFalse(record.saveInstallerConfigIfEligible { AppConfig(allowBluetooth = true) })
        val expected = initial.copy(config = config)
        assertEquals(expected, store.loadOrSeed(AppState()))
        assertEquals(listOf(initial, expected), published)
    }
}
