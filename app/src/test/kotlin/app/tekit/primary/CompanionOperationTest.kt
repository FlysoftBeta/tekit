package app.tekit.primary

import app.tekit.primary.PrimaryDaemonFixture.FakeDaemon
import app.tekit.protocol.CompanionRemoveResult
import app.tekit.protocol.CompanionSetupResult
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.state.AppState
import app.tekit.state.AppStateCodec
import app.tekit.state.AppStateStore
import app.tekit.state.CompanionSetupIntent
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CompanionOperationTest {
    @get:Rule val temp = TemporaryFolder()
    private val stateFile get() = temp.root.resolve(AppStateStore.FILE_NAME)

    @Test
    fun `automatic setup stays visible until the daemon result is saved`() =
        withController(CompanionSetupIntent.PENDING) { fixture, controller ->
            assertNull(controller.operation.value)
            val daemon = fixture.attachReady(1)
            val setup = daemon.next(Methods.CompanionSetup)
            assertEquals(CompanionOperation.SETUP, controller.operation.value)
            assertEquals(CompanionSetupIntent.PENDING, savedIntent())

            setup.success(Methods.CompanionSetup, CompanionSetupResult(emptyList()))
            controller.operation.first { it == null }
            assertEquals(CompanionSetupIntent.DONE, savedIntent())
        }

    @Test
    fun `manual setup is visible before dispatch and clears after an RPC failure`() = withController { fixture, controller ->
        val daemon = fixture.attachReady(1)
        val setup = async(start = CoroutineStart.UNDISPATCHED) { controller.retry() }
        assertEquals(CompanionOperation.SETUP, controller.operation.value)
        assertTrue(daemon.calls.tryReceive().isFailure)

        daemon.next(Methods.CompanionSetup).fail(ErrorCode.INTERNAL)
        assertTrue(setup.await()?.startsWith("域外 Companion 设置失败：") == true)
        assertNull(controller.operation.value)
        assertEquals(CompanionSetupIntent.PENDING, savedIntent())
    }

    @Test
    fun `removal outlives its page and excludes setup and a second removal`() = withController { fixture, controller ->
        val daemon = fixture.attachReady(1)
        val page = async(start = CoroutineStart.UNDISPATCHED) { controller.remove() }
        assertEquals(CompanionOperation.REMOVE, controller.operation.value)
        val removal = daemon.next(Methods.CompanionRemove)
        assertEquals(CompanionSetupIntent.MANUAL_ONLY, savedIntent())

        page.cancelAndJoin()
        assertEquals(CompanionOperation.REMOVE, controller.operation.value)
        assertEquals("域外 Companion 移除正在进行，请在移除结束后重试设置", controller.retry())
        val duplicate = runCatching { controller.remove() }.exceptionOrNull() as RpcException
        assertEquals(ErrorCode.UNAVAILABLE, duplicate.code)
        assertEquals(CompanionSetupIntent.MANUAL_ONLY, savedIntent())
        assertTrue(daemon.calls.tryReceive().isFailure)

        removal.success(Methods.CompanionRemove, CompanionRemoveResult(emptyList()))
        controller.operation.first { it == null }
        val setup = async(start = CoroutineStart.UNDISPATCHED) { controller.retry() }
        daemon.next(Methods.CompanionSetup).success(Methods.CompanionSetup, CompanionSetupResult(emptyList()))
        assertNull(setup.await())
        assertNull(controller.operation.value)
        assertEquals(CompanionSetupIntent.DONE, savedIntent())
    }

    @Test
    fun `failed removal keeps manual setup and allows a later explicit removal`() = withController { fixture, controller ->
        val daemon = fixture.attachReady(1)
        val failure = async(start = CoroutineStart.UNDISPATCHED) { runCatching { controller.remove() } }
        daemon.next(Methods.CompanionRemove).fail(ErrorCode.INTERNAL)
        assertEquals(ErrorCode.INTERNAL, (failure.await().exceptionOrNull() as RpcException).code)
        assertNull(controller.operation.value)
        assertEquals(CompanionSetupIntent.MANUAL_ONLY, savedIntent())

        controller.completeRemoval(daemon)
    }

    @Test
    fun `session replacement keeps the original removal reserved until its reply settles`() =
        withController { fixture, controller ->
            val original = fixture.attachReady(1)
            val removal = async(start = CoroutineStart.UNDISPATCHED) { runCatching { controller.remove() } }
            val oldCall = original.next(Methods.CompanionRemove)
            val replacement = fixture.attachReady(2)

            assertEquals(CompanionOperation.REMOVE, controller.operation.value)
            assertEquals("域外 Companion 移除正在进行，请在移除结束后重试设置", controller.retry())
            assertTrue(replacement.calls.tryReceive().isFailure)
            oldCall.success(Methods.CompanionRemove, CompanionRemoveResult(emptyList()))
            assertEquals(ErrorCode.DISCONNECTED, (removal.await().exceptionOrNull() as RpcException).code)
            assertNull(controller.operation.value)
            assertEquals(CompanionSetupIntent.MANUAL_ONLY, savedIntent())

            controller.completeRemoval(replacement)
        }

    @Test
    fun `failed intent save prevents dispatch and allows another removal after recovery`() =
        withController { fixture, controller ->
            val daemon = fixture.attachReady(1)
            val blocker = temp.newFolder("${AppStateStore.FILE_NAME}.tmp")

            val failure = runCatching { controller.remove() }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            assertNull(controller.operation.value)
            assertEquals(CompanionSetupIntent.DONE, savedIntent())
            assertTrue(daemon.calls.tryReceive().isFailure)

            Files.deleteIfExists(blocker.toPath())
            controller.completeRemoval(daemon)
        }

    @Test
    fun `cancelling the owner releases setup while the RPC is pending`() = withController { fixture, controller ->
        val daemon = fixture.attachReady(1)
        val setup = async(start = CoroutineStart.UNDISPATCHED) { runCatching { controller.retry() } }
        daemon.next(Methods.CompanionSetup)
        assertEquals(CompanionOperation.SETUP, controller.operation.value)

        fixture.scope.cancel()
        assertTrue(setup.await().exceptionOrNull() is CancellationException)
        assertNull(controller.operation.value)
        assertEquals(CompanionSetupIntent.PENDING, savedIntent())
    }

    @Test
    fun `cancelling the owner before dispatch releases removal`() = withController { fixture, controller ->
        val daemon = fixture.attachReady(1)
        val removal = async(start = CoroutineStart.UNDISPATCHED) { runCatching { controller.remove() } }
        assertEquals(CompanionOperation.REMOVE, controller.operation.value)
        assertTrue(daemon.calls.tryReceive().isFailure)

        fixture.scope.cancel()
        assertTrue(removal.await().exceptionOrNull() is CancellationException)
        assertNull(controller.operation.value)
        assertTrue(daemon.calls.tryReceive().isFailure)
        assertEquals(CompanionSetupIntent.MANUAL_ONLY, savedIntent())
    }

    private fun withController(
        intent: CompanionSetupIntent = CompanionSetupIntent.DONE,
        test: suspend CoroutineScope.(PrimaryDaemonFixture, PrimaryCompanionSetup) -> Unit,
    ) = runBlocking {
        withTimeout(5_000) {
            val appScope = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext.job))
            try {
                val fixture = PrimaryDaemonFixture(appScope)
                val store = AppStateStore(stateFile)
                store.loadOrSeed(AppState(companionSetupIntent = intent))
                val record = fixture.startRecord(store)
                val controller = PrimaryCompanionSetup(appScope, record, fixture.session) { message, _ -> error(message) }
                fixture.onReady = controller::onDaemonReady
                test(fixture, controller)
            } finally {
                appScope.cancel()
            }
        }
    }

    private fun savedIntent(): CompanionSetupIntent = AppStateCodec.decode(stateFile.readText()).companionSetupIntent

    private suspend fun PrimaryCompanionSetup.completeRemoval(daemon: FakeDaemon) = coroutineScope {
        val removal = async(start = CoroutineStart.UNDISPATCHED) { remove() }
        daemon.next(Methods.CompanionRemove).success(Methods.CompanionRemove, CompanionRemoveResult(emptyList()))
        assertTrue(removal.await().failures.isEmpty())
        assertNull(operation.value)
        assertEquals(CompanionSetupIntent.MANUAL_ONLY, savedIntent())
    }
}
