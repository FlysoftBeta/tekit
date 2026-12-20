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
            store.save(saved)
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
}
