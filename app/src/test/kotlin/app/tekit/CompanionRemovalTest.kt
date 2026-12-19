package app.tekit

import app.tekit.primary.CompanionRemoval
import app.tekit.protocol.CompanionRemoveResult
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.state.AppState
import app.tekit.state.AppStateStore
import app.tekit.state.CompanionSetupIntent
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CompanionRemovalTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun `manual-only setup is persisted before the daemon call`() = runBlocking {
        val store = AppStateStore(File(temp.root, "app-state.json"))
        store.save(AppState(companionSetupIntent = CompanionSetupIntent.PENDING))
        var observedBeforeCall: CompanionSetupIntent? = null

        val result =
            CompanionRemoval.afterDisablingAutomaticSetup(
                disableAutomaticSetup = { store.update(CompanionRemoval::manualSetupOnly) },
                call = {
                    observedBeforeCall = store.load().companionSetupIntent
                    CompanionRemoveResult(emptyList())
                },
            )

        assertTrue(result.failures.isEmpty())
        assertEquals(CompanionSetupIntent.MANUAL_ONLY, observedBeforeCall)
        assertEquals(CompanionSetupIntent.MANUAL_ONLY, store.load().companionSetupIntent)
    }

    @Test
    fun `a lost daemon reply keeps manual-only setup`() = runBlocking {
        val store = AppStateStore(File(temp.root, "app-state.json"))
        store.save(AppState(companionSetupIntent = CompanionSetupIntent.DONE))
        var observedBeforeCall: CompanionSetupIntent? = null
        var failure: RpcException? = null

        try {
            CompanionRemoval.afterDisablingAutomaticSetup(
                disableAutomaticSetup = { store.update(CompanionRemoval::manualSetupOnly) },
                call = {
                    observedBeforeCall = store.load().companionSetupIntent
                    throw RpcException(ErrorCode.DISCONNECTED, "reply lost")
                },
            )
        } catch (caught: RpcException) {
            failure = caught
        }

        assertNotNull(failure)
        assertEquals(CompanionSetupIntent.MANUAL_ONLY, observedBeforeCall)
        assertEquals(CompanionSetupIntent.MANUAL_ONLY, store.load().companionSetupIntent)
    }

    @Test
    fun `a failed intent write never calls the daemon`() = runBlocking {
        var called = false
        var failure: IllegalStateException? = null

        try {
            CompanionRemoval.afterDisablingAutomaticSetup(
                disableAutomaticSetup = { throw IllegalStateException("disk") },
                call = {
                    called = true
                    CompanionRemoveResult(emptyList())
                },
            )
        } catch (caught: IllegalStateException) {
            failure = caught
        }

        assertNotNull(failure)
        assertFalse(called)
    }
}
