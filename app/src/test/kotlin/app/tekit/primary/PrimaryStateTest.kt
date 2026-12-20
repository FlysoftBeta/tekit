package app.tekit.primary

import app.tekit.state.AppConfig
import app.tekit.state.AppState
import app.tekit.state.AppStateStore
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        assertFalse(record.saveInstallerConfigIfEligible { error("unreadable state accepts no installer config") })
        assertTrue(errors.single().contains("app-state.json"))
        assertEquals(original, file.readText())
    }

    @Test(timeout = 5_000)
    fun installerConfigSuspendsWhileLoadingAndACancelledRequestCannotSave() = runBlocking {
        val store = AppStateStore(temp.root.resolve(AppStateStore.FILE_NAME))
        var published = AppState()
        val record = PrimaryState(
            store = store,
            scope = this,
            readPublished = { published },
            publish = { next, _ -> published = next },
            reportError = { error(it) },
        )
        record.start { assertTrue(it) }
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) {
            record.saveInstallerConfigIfEligible { error("cancelled request reached config decoding") }
        }

        assertFalse(cancelled.isCompleted)
        assertFalse(record.loaded)
        cancelled.cancel()
        val config = AppConfig(usbDebugging = true)
        val current = async(start = CoroutineStart.UNDISPATCHED) {
            record.saveInstallerConfigIfEligible { config }
        }

        assertTrue(current.await())
        assertTrue(cancelled.isCancelled)
        assertEquals(config, record.state.config)
        assertEquals(config, store.loadOrSeed(AppState()).config)
    }

    @Test
    fun installerConfigPreservesAnExplicitConfigSavedAfterFreshLoad() = runBlocking {
        val store = AppStateStore(temp.root.resolve(AppStateStore.FILE_NAME))
        var published = AppState()
        val record = PrimaryState(
            store = store,
            scope = this,
            readPublished = { published },
            publish = { next, _ -> published = next },
            reportError = { error(it) },
        )
        record.start { assertTrue(it) }
        record.awaitLoad()
        val edited = record.persistConfig { it.copy(allowBluetooth = true) }

        assertFalse(record.saveInstallerConfigIfEligible { error("user config accepts no installer config") })
        assertEquals(edited, record.state)
        assertEquals(edited, store.loadOrSeed(AppState()))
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
        val failure = runCatching {
            record.saveInstallerConfigIfEligible { config }
        }.exceptionOrNull()
        assertTrue(failure is IllegalStateException && failure.message.orEmpty().contains("cannot write app state"))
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
