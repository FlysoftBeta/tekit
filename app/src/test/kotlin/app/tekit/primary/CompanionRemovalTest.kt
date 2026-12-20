package app.tekit.primary

import app.tekit.protocol.CompanionRemoveResult
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.state.AppState
import app.tekit.state.AppStateCodec
import app.tekit.state.AppStateStore
import app.tekit.state.CompanionSetupIntent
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
        val file = temp.root.resolve(AppStateStore.FILE_NAME)
        val store = AppStateStore(file)
        store.loadOrSeed(AppState(companionSetupIntent = CompanionSetupIntent.PENDING))
        var observedBeforeCall: CompanionSetupIntent? = null

        val result =
            CompanionRemoval.afterDisablingAutomaticSetup(
                disableAutomaticSetup = { store.update(CompanionRemoval::manualSetupOnly) },
                call = {
                    observedBeforeCall = AppStateCodec.decode(file.readText()).companionSetupIntent
                    CompanionRemoveResult(emptyList())
                },
            )

        assertTrue(result.failures.isEmpty())
        assertEquals(CompanionSetupIntent.MANUAL_ONLY, observedBeforeCall)
        assertEquals(CompanionSetupIntent.MANUAL_ONLY, AppStateCodec.decode(file.readText()).companionSetupIntent)
    }

    @Test
    fun `a lost daemon reply keeps manual-only setup`() = runBlocking {
        val file = temp.root.resolve(AppStateStore.FILE_NAME)
        val store = AppStateStore(file)
        store.loadOrSeed(AppState(companionSetupIntent = CompanionSetupIntent.DONE))
        var observedBeforeCall: CompanionSetupIntent? = null
        var failure: RpcException? = null

        try {
            CompanionRemoval.afterDisablingAutomaticSetup(
                disableAutomaticSetup = { store.update(CompanionRemoval::manualSetupOnly) },
                call = {
                    observedBeforeCall = AppStateCodec.decode(file.readText()).companionSetupIntent
                    throw RpcException(ErrorCode.DISCONNECTED, "reply lost")
                },
            )
        } catch (caught: RpcException) {
            failure = caught
        }

        assertNotNull(failure)
        assertEquals(CompanionSetupIntent.MANUAL_ONLY, observedBeforeCall)
        assertEquals(CompanionSetupIntent.MANUAL_ONLY, AppStateCodec.decode(file.readText()).companionSetupIntent)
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
