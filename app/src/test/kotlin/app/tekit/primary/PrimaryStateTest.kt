package app.tekit.primary

import app.tekit.state.AppState
import app.tekit.state.AppStateStore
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
}
