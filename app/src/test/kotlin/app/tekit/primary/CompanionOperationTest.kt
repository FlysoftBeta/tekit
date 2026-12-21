package app.tekit.primary

import app.tekit.primary.PrimaryDaemonFixture.FakeDaemon
import app.tekit.protocol.CompanionRemoveFailure
import app.tekit.protocol.CompanionRemoveResult
import app.tekit.protocol.CompanionSetupFailure
import app.tekit.protocol.CompanionSetupResult
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcError
import app.tekit.protocol.RpcException
import app.tekit.sharing.CompanionSession
import app.tekit.sharing.PrimarySharingView
import app.tekit.state.AppState
import app.tekit.state.AppStateCodec
import app.tekit.state.AppStateStore
import app.tekit.state.CompanionSetupIntent
import app.tekit.state.DockOpenMode
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class CompanionOperationTest {
    @get:Rule val temp = TemporaryFolder()
    private val stateFile get() = temp.root.resolve(AppStateStore.FILE_NAME)

    @Test
    fun `automatic setup stays reserved until the confirmed result is saved after an IO failure`() =
        withController(AppState(companionSetupIntent = CompanionSetupIntent.PENDING)) { fixture, controller ->
            val offers = observeConnectionOffers(controller)
            assertNull(controller.operation.value)
            val daemon = fixture.attachReady(1)
            val setup = daemon.next(Methods.CompanionSetup)
            assertEquals(CompanionOperation.SETUP, controller.operation.value)
            assertEquals(CompanionSetupIntent.PENDING, savedIntent())

            val blocker = blockRecordWrites()
            setup.success(Methods.CompanionSetup, CompanionSetupResult(emptyList()))
            advanceTimeBy(1_999)
            runCurrent()
            assertEquals(CompanionOperation.SETUP, controller.operation.value)
            assertEquals(CompanionSetupIntent.PENDING, savedIntent())
            assertFalse(savedState().companionInstalled)
            assertTrue(offers.isEmpty())

            unblockRecordWrites(blocker)
            advanceTimeBy(1)
            runCurrent()
            assertNull(controller.operation.value)
            assertEquals(CompanionSetupIntent.DONE, savedIntent())
            assertTrue(savedState().companionInstalled)
            assertTrue(daemon.calls.tryReceive().isFailure)
            assertEquals(listOf(PrimarySharingView.Inactive), offers)

            fixture.attachReady(2)
            runCurrent()
            assertEquals(listOf(PrimarySharingView.Inactive), offers)
        }

    @Test
    fun `automatic setup completed without a waiting window offers no connection on return`() =
        withController(AppState(companionSetupIntent = CompanionSetupIntent.PENDING)) { fixture, controller ->
            val daemon = fixture.attachReady(1)
            daemon.next(Methods.CompanionSetup).success(Methods.CompanionSetup, CompanionSetupResult(emptyList()))
            runCurrent()
            assertEquals(CompanionSetupIntent.DONE, savedIntent())

            val offers = observeConnectionOffers(controller)
            runCurrent()
            assertTrue(offers.isEmpty())
        }

    @Test
    fun `automatic setup for a known Companion installation offers no connection`() =
        withController(AppState(companionSetupIntent = CompanionSetupIntent.PENDING, companionInstalled = true)) { fixture, controller ->
            val offers = observeConnectionOffers(controller)
            val daemon = fixture.attachReady(1)
            daemon.next(Methods.CompanionSetup).success(Methods.CompanionSetup, CompanionSetupResult(emptyList()))
            runCurrent()

            assertEquals(CompanionSetupIntent.DONE, savedIntent())
            assertTrue(offers.isEmpty())
        }

    @Test
    fun `a peer that connects then disconnects during automatic setup prevents the offer`() {
        val sessions = MutableStateFlow<CompanionSession?>(null)
        withController(AppState(companionSetupIntent = CompanionSetupIntent.PENDING), sessions) { fixture, controller ->
            controller.observeConnection()
            val offers = observeConnectionOffers(controller)
            val daemon = fixture.attachReady(1)
            val setup = daemon.next(Methods.CompanionSetup)
            sessions.value = CompanionSession(1L, false)
            runCurrent()
            assertTrue(savedState().companionInstalled)
            sessions.value = null

            setup.success(Methods.CompanionSetup, CompanionSetupResult(emptyList()))
            runCurrent()
            assertEquals(CompanionSetupIntent.DONE, savedIntent())
            assertTrue(offers.isEmpty())
        }
    }

    @Test
    fun `automatic setup offers a connection when Daemon dies after the record is saved`() {
        lateinit var daemon: FakeDaemon
        withController(
            initial = AppState(companionSetupIntent = CompanionSetupIntent.PENDING),
            onPublish = { if (it.companionSetupIntent == CompanionSetupIntent.DONE) daemon.binderAlive = false },
        ) { fixture, controller ->
            val offers = observeConnectionOffers(controller)
            daemon = fixture.attachReady(1)
            daemon.next(Methods.CompanionSetup).success(Methods.CompanionSetup, CompanionSetupResult(emptyList()))
            runCurrent()

            assertTrue(savedState().companionInstalled)
            assertFalse(daemon.binderAlive)
            assertEquals(listOf(PrimarySharingView.Inactive), offers)
        }
    }

    @Test
    fun `automatic setup offers a connection when Daemon changes during the grant read`() {
        lateinit var replaceDaemon: () -> Unit
        var reads = 0
        withController(
            initial = AppState(companionSetupIntent = CompanionSetupIntent.PENDING),
            readSharing = {
                reads++
                replaceDaemon()
                PrimarySharingView.Inactive
            },
        ) { fixture, controller ->
            replaceDaemon = { fixture.attach(FakeDaemon(), 2) }
            val offers = observeConnectionOffers(controller)
            val daemon = fixture.attachReady(1)
            daemon.next(Methods.CompanionSetup).success(Methods.CompanionSetup, CompanionSetupResult(emptyList()))
            runCurrent()

            assertEquals(CompanionSetupIntent.DONE, savedIntent())
            assertEquals(1, reads)
            assertEquals(listOf(PrimarySharingView.Inactive), offers)
        }
    }

    @Test
    fun `explicit setup offers a connection after Daemon replacement before the grant read`() =
        withController(AppState(companionSetupIntent = CompanionSetupIntent.MANUAL_ONLY)) { fixture, controller ->
            val daemon = fixture.attachReady(1)
            val setup = async(start = CoroutineStart.UNDISPATCHED) {
                controller.retry(
                    onInstalled = { fixture.attach(FakeDaemon(), 2) },
                    windowEligible = { true },
                )
            }
            daemon.next(Methods.CompanionSetup).success(Methods.CompanionSetup, CompanionSetupResult(emptyList()))

            assertEquals(CompanionSetupCompletion.Completed(PrimarySharingView.Inactive), setup.await())
            assertEquals(CompanionSetupIntent.DONE, savedIntent())
            assertTrue(savedState().companionInstalled)
        }

    @Test
    fun `a peer that connects then disconnects during explicit setup prevents the offer`() {
        var lastPeer = 0L
        val sessions = MutableStateFlow<CompanionSession?>(null)
        withController(
            initial = AppState(companionSetupIntent = CompanionSetupIntent.MANUAL_ONLY),
            sessions = sessions,
            lastSessionId = { lastPeer },
        ) { fixture, controller ->
            val daemon = fixture.attachReady(1)
            val setup = async(start = CoroutineStart.UNDISPATCHED) { controller.retry(windowEligible = { true }) }
            val call = daemon.next(Methods.CompanionSetup)

            sessions.value = CompanionSession(++lastPeer, false)
            sessions.value = null
            call.success(Methods.CompanionSetup, CompanionSetupResult(emptyList()))

            assertEquals(CompanionSetupCompletion.Completed(null), setup.await())
            assertEquals(CompanionSetupIntent.DONE, savedIntent())
        }
    }

    @Test
    fun `a newer setup that settles during the grant read invalidates the older offer`() {
        lateinit var completeNewerSetup: () -> Unit
        var reads = 0
        withController(
            initial = AppState(companionSetupIntent = CompanionSetupIntent.MANUAL_ONLY),
            readSharing = {
                reads++
                completeNewerSetup()
                PrimarySharingView.Inactive
            },
        ) { fixture, controller ->
            val daemon = fixture.attachReady(1)
            completeNewerSetup = {
                val laterSetup = async(start = CoroutineStart.UNDISPATCHED) { controller.retry() }
                runCurrent()
                daemon.calls.tryReceive().getOrThrow().also { call ->
                    assertEquals(Methods.CompanionSetup.name, call.name)
                    call.success(Methods.CompanionSetup, CompanionSetupResult(emptyList()))
                }
                runCurrent()
                assertEquals(CompanionSetupCompletion.Completed(null), laterSetup.getCompleted())
                assertNull(controller.operation.value)
                assertEquals(CompanionSetupIntent.DONE, savedIntent())
            }
            val setup = async(start = CoroutineStart.UNDISPATCHED) { controller.retry(windowEligible = { true }) }
            daemon.next(Methods.CompanionSetup).success(Methods.CompanionSetup, CompanionSetupResult(emptyList()))

            assertEquals(CompanionSetupCompletion.Completed(null), setup.await())
            assertEquals(1, reads)
        }
    }

    @Test
    fun `a new installation cannot inherit a previous installation's handoff`() {
        lateinit var replaceInstallation: () -> Unit
        withController(
            initial = AppState(companionSetupIntent = CompanionSetupIntent.MANUAL_ONLY),
            readSharing = {
                replaceInstallation()
                PrimarySharingView.Inactive
            },
        ) { fixture, controller ->
            val daemon = fixture.attachReady(1)
            replaceInstallation = {
                for (installed in listOf(false, true)) {
                    controller.refreshInstallation()
                    runCurrent()
                    val call = daemon.calls.tryReceive().getOrThrow()
                    assertEquals(Methods.CompanionInstalled.name, call.name)
                    call.success(Methods.CompanionInstalled, installed)
                    runCurrent()
                    assertEquals(installed, savedState().companionInstalled)
                }
            }
            val setup = async(start = CoroutineStart.UNDISPATCHED) { controller.retry(windowEligible = { true }) }
            daemon.next(Methods.CompanionSetup).success(Methods.CompanionSetup, CompanionSetupResult(emptyList()))

            assertEquals(CompanionSetupCompletion.Completed(null), setup.await())
            assertTrue(savedState().companionInstalled)
        }
    }

    @Test
    fun `explicit setup only offers an inactive grant to an eligible window`() {
        var sharing = PrimarySharingView.Inactive
        var reads = 0
        var foreground = true
        var pauseDuringRead = false
        var announced = false
        withController(
            initial = AppState(companionSetupIntent = CompanionSetupIntent.MANUAL_ONLY),
            readSharing = {
                assertEquals(CompanionSetupIntent.DONE, savedIntent())
                assertTrue(announced)
                reads++
                if (pauseDuringRead) foreground = false
                sharing
            },
        ) { fixture, controller ->
            val daemon = fixture.attachReady(1)
            suspend fun completeSetup(): CompanionSetupCompletion {
                announced = false
                val setup = async(start = CoroutineStart.UNDISPATCHED) {
                    controller.retry(onInstalled = { announced = true }, windowEligible = { foreground })
                }
                daemon.next(Methods.CompanionSetup).success(Methods.CompanionSetup, CompanionSetupResult(emptyList()))
                return setup.await().also { assertTrue(announced) }
            }

            for (view in PrimarySharingView.entries) {
                sharing = view
                assertEquals(
                    CompanionSetupCompletion.Completed(view.takeIf { it == PrimarySharingView.Inactive }),
                    completeSetup(),
                )
            }
            assertEquals(PrimarySharingView.entries.size, reads)
            sharing = PrimarySharingView.Inactive
            pauseDuringRead = true
            assertEquals(CompanionSetupCompletion.Completed(null), completeSetup())
            assertEquals(PrimarySharingView.entries.size + 1, reads)
            assertEquals(CompanionSetupCompletion.Completed(null), completeSetup())
            assertEquals(PrimarySharingView.entries.size + 1, reads)
        }
    }

    @Test
    fun `cancelling the window during the grant read keeps the installation and drops the handoff`() {
        lateinit var cancelRequest: () -> Unit
        withController(
            initial = AppState(companionSetupIntent = CompanionSetupIntent.MANUAL_ONLY),
            readSharing = {
                cancelRequest()
                PrimarySharingView.Inactive
            },
        ) { fixture, controller ->
            val daemon = fixture.attachReady(1)
            val setup = async(start = CoroutineStart.UNDISPATCHED) { controller.retry { true } }
            cancelRequest = { setup.cancel() }
            daemon.next(Methods.CompanionSetup).success(Methods.CompanionSetup, CompanionSetupResult(emptyList()))
            setup.join()

            assertTrue(setup.isCancelled)
            assertEquals(CompanionSetupIntent.DONE, savedIntent())
            assertTrue(savedState().companionInstalled)
            assertNull(controller.operation.value)
        }
    }

    @Test
    fun `installation readback keeps evidence on failure and clears Home on confirmed absence`() {
        val initial = AppState(
            companionSetupIntent = CompanionSetupIntent.MANUAL_ONLY,
            companionInstalled = true,
            dockOpenMode = DockOpenMode.HOME,
        )
        val publications = mutableListOf<AppState>()
        withController(initial, onPublish = { publications += it }) { fixture, controller ->
            controller.refreshInstallation()
            runCurrent()
            val daemon = fixture.attachReady(1)
            assertTrue(daemon.calls.tryReceive().isFailure)
            publications.clear()

            controller.refreshInstallation()
            val unchanged = daemon.next(Methods.CompanionInstalled)
            controller.refreshInstallation()
            runCurrent()
            assertTrue(daemon.calls.tryReceive().isFailure)
            unchanged.success(Methods.CompanionInstalled, true)
            runCurrent()
            assertTrue(publications.isEmpty())

            controller.refreshInstallation()
            daemon.next(Methods.CompanionInstalled).fail(ErrorCode.UNAVAILABLE)
            runCurrent()
            assertEquals(initial, savedState())
            assertTrue(publications.isEmpty())

            controller.refreshInstallation()
            daemon.next(Methods.CompanionInstalled).success(Methods.CompanionInstalled, false)
            runCurrent()
            val absent = initial.copy(companionInstalled = false, dockOpenMode = DockOpenMode.OFF)
            assertEquals(absent, savedState())
            assertEquals(listOf(absent), publications)
        }
    }

    @Test
    fun `a replacement Daemon can confirm presence while an older read is outstanding`() =
        withController(
            AppState(companionSetupIntent = CompanionSetupIntent.MANUAL_ONLY, dockOpenMode = DockOpenMode.OVERLAY),
        ) { fixture, controller ->
            val original = fixture.attachReady(1)
            controller.refreshInstallation()
            val stale = original.next(Methods.CompanionInstalled)

            val replacement = fixture.attachReady(2)
            controller.refreshInstallation()
            replacement.next(Methods.CompanionInstalled).success(Methods.CompanionInstalled, true)
            runCurrent()
            stale.success(Methods.CompanionInstalled, false)
            runCurrent()

            assertTrue(savedState().companionInstalled)
            assertEquals(DockOpenMode.OVERLAY, savedState().dockOpenMode)
            assertEquals(CompanionSetupIntent.MANUAL_ONLY, savedIntent())
        }

    @Test
    fun `installation reads cannot overwrite a completed setup or removal`() =
        withController(AppState(companionSetupIntent = CompanionSetupIntent.MANUAL_ONLY)) { fixture, controller ->
            val daemon = fixture.attachReady(1)
            controller.refreshInstallation()
            val staleAbsence = daemon.next(Methods.CompanionInstalled)
            val setup = async(start = CoroutineStart.UNDISPATCHED) { controller.retry() }
            val setupCall = daemon.next(Methods.CompanionSetup)
            controller.refreshInstallation()
            runCurrent()
            assertTrue(daemon.calls.tryReceive().isFailure)

            setupCall.success(Methods.CompanionSetup, CompanionSetupResult(emptyList()))
            assertEquals(CompanionSetupCompletion.Completed(null), setup.await())
            staleAbsence.success(Methods.CompanionInstalled, false)
            runCurrent()
            assertTrue(savedState().companionInstalled)

            controller.refreshInstallation()
            val stalePresence = daemon.next(Methods.CompanionInstalled)
            controller.completeRemoval(daemon)
            stalePresence.success(Methods.CompanionInstalled, true)
            runCurrent()
            assertFalse(savedState().companionInstalled)
            assertEquals(CompanionSetupIntent.MANUAL_ONLY, savedIntent())
        }

    @Test
    fun `a complete peer lifetime between observations invalidates an earlier absence read`() {
        var lastPeer = 0L
        val installed = AppState(companionInstalled = true, dockOpenMode = DockOpenMode.HOME)
        withController(installed, lastSessionId = { lastPeer }) { fixture, controller ->
            val daemon = fixture.attachReady(1)
            controller.refreshInstallation()
            val stale = daemon.next(Methods.CompanionInstalled)
            lastPeer++
            stale.success(Methods.CompanionInstalled, false)
            runCurrent()
            assertEquals(installed, savedState())
        }
    }

    @Test
    fun `an observed Companion connection supersedes an earlier installation read`() {
        val sessions = MutableStateFlow<CompanionSession?>(null)
        withController(AppState(companionSetupIntent = CompanionSetupIntent.MANUAL_ONLY), sessions) { fixture, controller ->
            controller.observeConnection()
            val daemon = fixture.attachReady(1)
            controller.refreshInstallation()
            val stale = daemon.next(Methods.CompanionInstalled)
            sessions.value = CompanionSession(1, false)
            runCurrent()
            assertTrue(savedState().companionInstalled)
            controller.refreshInstallation()
            runCurrent()
            assertTrue(daemon.calls.tryReceive().isFailure)

            sessions.value = null
            stale.success(Methods.CompanionInstalled, false)
            runCurrent()
            assertTrue(savedState().companionInstalled)
        }
    }

    @Test
    fun `manual setup is visible before dispatch and clears after an RPC failure`() = withController { fixture, controller ->
        val daemon = fixture.attachReady(1)
        val setup = async(start = CoroutineStart.UNDISPATCHED) { controller.retry() }
        assertEquals(CompanionOperation.SETUP, controller.operation.value)
        assertTrue(daemon.calls.tryReceive().isFailure)

        daemon.next(Methods.CompanionSetup).fail(ErrorCode.INTERNAL)
        assertTrue((setup.await() as CompanionSetupCompletion.Failed).message.startsWith("域外 Companion 设置失败："))
        assertNull(controller.operation.value)
        assertEquals(CompanionSetupIntent.PENDING, savedIntent())
        assertFalse(savedState().companionInstalled)
    }

    @Test
    fun `confirmed setup reports a persistent local write failure when its retries expire`() =
        withController { fixture, controller ->
            val daemon = fixture.attachReady(1)
            val setup = async(start = CoroutineStart.UNDISPATCHED) { controller.retry() }
            val call = daemon.next(Methods.CompanionSetup)
            blockRecordWrites()
            call.success(Methods.CompanionSetup, CompanionSetupResult(emptyList()))
            advanceTimeBy(1_999)
            runCurrent()
            assertFalse(setup.isCompleted)
            assertEquals(CompanionOperation.SETUP, controller.operation.value)
            assertEquals(CompanionSetupCompletion.Failed("域外 Companion 设置正在进行"), controller.retry())

            advanceTimeBy(1)
            runCurrent()
            assertTrue(setup.isCompleted)
            assertTrue((setup.await() as CompanionSetupCompletion.Failed).message.startsWith("保存已确认的域外 Companion 设置结果失败："))
            assertEquals(CompanionSetupIntent.PENDING, savedIntent())
            assertFalse(savedState().companionInstalled)
            assertNull(controller.operation.value)
            assertTrue(daemon.calls.tryReceive().isFailure)
        }

    @Test
    fun `confirmed setup cannot save on a replacement ready attachment after a write failure`() =
        withController(readSharing = { error("An unsettled setup must not read the grant") }) { fixture, controller ->
            val original = fixture.attachReady(1)
            val setup = async(start = CoroutineStart.UNDISPATCHED) {
                controller.retry(
                    onInstalled = { error("An unsettled setup must not report success") },
                    windowEligible = { true },
                )
            }
            val call = original.next(Methods.CompanionSetup)
            val blocker = blockRecordWrites()
            call.success(Methods.CompanionSetup, CompanionSetupResult(emptyList()))
            runCurrent()
            assertEquals(CompanionOperation.SETUP, controller.operation.value)

            unblockRecordWrites(blocker)
            val replacement = fixture.attachReady(2)
            assertEquals(CompanionOperation.SETUP, controller.operation.value)
            advanceTimeBy(1_000)
            runCurrent()
            assertTrue(setup.isCompleted)
            assertEquals(CompanionSetupCompletion.Failed("daemon 连接已变化，无法确认域外 Companion 设置"), setup.await())
            assertEquals(CompanionSetupIntent.PENDING, savedIntent())
            assertFalse(savedState().companionInstalled)
            assertNull(controller.operation.value)
            assertTrue(original.calls.tryReceive().isFailure)
            assertTrue(replacement.calls.tryReceive().isFailure)
        }

    @Test
    fun `a setup record retry preserves manual only intent saved during the retry wait`() =
        withController { fixture, controller ->
            val daemon = fixture.attachReady(1)
            val setup = async(start = CoroutineStart.UNDISPATCHED) { controller.retry() }
            val call = daemon.next(Methods.CompanionSetup)
            val blocker = blockRecordWrites()
            call.success(Methods.CompanionSetup, CompanionSetupResult(emptyList()))
            runCurrent()

            unblockRecordWrites(blocker)
            val removal = controller.remove() as CompanionRemovalCompletion.Failed
            assertEquals(ErrorCode.UNAVAILABLE, (removal.failure as RpcException).code)
            assertFalse(removal.unconfirmed)
            assertEquals(CompanionSetupIntent.MANUAL_ONLY, savedIntent())
            assertEquals(CompanionOperation.SETUP, controller.operation.value)

            advanceTimeBy(1_000)
            runCurrent()
            assertTrue(setup.isCompleted)
            assertEquals(CompanionSetupCompletion.Completed(null), setup.await())
            assertEquals(CompanionSetupIntent.MANUAL_ONLY, savedIntent())
            assertTrue(savedState().companionInstalled)
            assertNull(controller.operation.value)
            assertTrue(daemon.calls.tryReceive().isFailure)
        }

    @Test
    fun `partial setup records installation after a write retry and preserves manual only intent`() =
        withController { fixture, controller ->
            val daemon = fixture.attachReady(1)
            val setup = async(start = CoroutineStart.UNDISPATCHED) { controller.retry() }
            val call = daemon.next(Methods.CompanionSetup)
            val blocker = blockRecordWrites()
            call.success(Methods.CompanionSetup, failedSetup(installationConfirmed = true))
            runCurrent()
            assertEquals(CompanionOperation.SETUP, controller.operation.value)
            assertFalse(savedState().companionInstalled)

            unblockRecordWrites(blocker)
            val removal = controller.remove() as CompanionRemovalCompletion.Failed
            assertEquals(ErrorCode.UNAVAILABLE, (removal.failure as RpcException).code)
            advanceTimeBy(1_000)
            runCurrent()

            assertEquals(CompanionSetupCompletion.Failed(SETUP_FAILURE_MESSAGE), setup.await())
            assertEquals(CompanionSetupIntent.MANUAL_ONLY, savedIntent())
            assertTrue(savedState().companionInstalled)
            assertNull(controller.operation.value)
            assertTrue(daemon.calls.tryReceive().isFailure)
        }

    @Test
    fun `partial setup keeps its failure when a replacement attachment prevents the record retry`() =
        withController { fixture, controller ->
            val original = fixture.attachReady(1)
            val setup = async(start = CoroutineStart.UNDISPATCHED) { controller.retry() }
            val call = original.next(Methods.CompanionSetup)
            val blocker = blockRecordWrites()
            call.success(Methods.CompanionSetup, failedSetup(installationConfirmed = true))
            runCurrent()
            assertEquals(CompanionOperation.SETUP, controller.operation.value)

            unblockRecordWrites(blocker)
            val replacement = fixture.attachReady(2)
            advanceTimeBy(1_000)
            runCurrent()

            assertEquals(CompanionSetupCompletion.Failed(SETUP_FAILURE_MESSAGE), setup.await())
            assertEquals(CompanionSetupIntent.PENDING, savedIntent())
            assertFalse(savedState().companionInstalled)
            assertNull(controller.operation.value)
            assertTrue(replacement.calls.tryReceive().isFailure)
        }

    @Test
    fun `partial setup leaves a known installation record untouched regardless of readback`() {
        val initial = AppState(companionInstalled = true, dockOpenMode = DockOpenMode.HOME)
        val published = mutableListOf<AppState>()
        withController(initial, onPublish = { published += it }) { fixture, controller ->
            val daemon = fixture.attachReady(1)
            val pending = initial.copy(companionSetupIntent = CompanionSetupIntent.PENDING)
            for (installationConfirmed in listOf(true, false)) {
                val setup = async(start = CoroutineStart.UNDISPATCHED) { controller.retry() }
                val call = daemon.next(Methods.CompanionSetup)
                val publicationsBeforeReply = published.size
                call.success(Methods.CompanionSetup, failedSetup(installationConfirmed))

                assertEquals(CompanionSetupCompletion.Failed(SETUP_FAILURE_MESSAGE), setup.await())
                assertEquals(publicationsBeforeReply, published.size)
                assertEquals(pending, savedState())
                assertNull(controller.operation.value)
                assertTrue(daemon.calls.tryReceive().isFailure)
            }
        }
    }

    @Test
    fun `removal outlives its page and excludes setup and a second removal`() = withController { fixture, controller ->
        val offers = observeConnectionOffers(controller)
        val daemon = fixture.attachReady(1)
        val page = async(start = CoroutineStart.UNDISPATCHED) { controller.remove() }
        assertEquals(CompanionOperation.REMOVE, controller.operation.value)
        val removal = daemon.next(Methods.CompanionRemove)
        assertEquals(CompanionSetupIntent.MANUAL_ONLY, savedIntent())

        page.cancelAndJoin()
        assertEquals(CompanionOperation.REMOVE, controller.operation.value)
        assertEquals(CompanionSetupCompletion.Failed("域外 Companion 移除正在进行，请在移除结束后重试设置"), controller.retry())
        val duplicate = controller.remove() as CompanionRemovalCompletion.Failed
        assertEquals(ErrorCode.UNAVAILABLE, (duplicate.failure as RpcException).code)
        assertEquals(CompanionSetupIntent.MANUAL_ONLY, savedIntent())
        assertTrue(daemon.calls.tryReceive().isFailure)

        removal.success(Methods.CompanionRemove, CompanionRemoveResult(emptyList()))
        controller.operation.first { it == null }
        val setup = async(start = CoroutineStart.UNDISPATCHED) { controller.retry() }
        daemon.next(Methods.CompanionSetup).success(Methods.CompanionSetup, CompanionSetupResult(emptyList()))
        assertEquals(CompanionSetupCompletion.Completed(null), setup.await())
        assertNull(controller.operation.value)
        assertEquals(CompanionSetupIntent.DONE, savedIntent())
        runCurrent()
        assertTrue(offers.isEmpty())
    }

    @Test
    fun `unconfirmed removal preserves Home and allows a later confirmed removal`() =
        withController(AppState(companionInstalled = true, dockOpenMode = DockOpenMode.HOME)) { fixture, controller ->
            val daemon = fixture.attachReady(1)
            for (code in listOf(ErrorCode.INTERNAL, ErrorCode.PROTOCOL)) {
                val removal = async(start = CoroutineStart.UNDISPATCHED) { controller.remove() }
                daemon.next(Methods.CompanionRemove).fail(code)
                val failure = removal.await() as CompanionRemovalCompletion.Failed
                assertEquals(code, (failure.failure as RpcException).code)
                assertTrue(failure.unconfirmed)
            }
            val removal = async(start = CoroutineStart.UNDISPATCHED) { controller.remove() }
            val reply = CompanionRemoveResult(
                listOf(CompanionRemoveFailure(RpcError(ErrorCode.TIMEOUT, "no readback"))),
            )
            daemon.next(Methods.CompanionRemove).success(Methods.CompanionRemove, reply)
            val incomplete = removal.await() as CompanionRemovalCompletion.Incomplete
            assertEquals(reply, incomplete.reply)
            assertTrue(incomplete.unconfirmed)
            assertNull(controller.operation.value)
            assertEquals(CompanionSetupIntent.MANUAL_ONLY, savedIntent())
            assertTrue(savedState().companionInstalled)
            assertEquals(DockOpenMode.HOME, savedState().dockOpenMode)

            controller.completeRemoval(daemon)
            assertFalse(savedState().companionInstalled)
            assertEquals(DockOpenMode.OFF, savedState().dockOpenMode)
        }

    @Test
    fun `confirmed removal preserves Overlay and ignores the pending confirmation of the removed peer`() {
        val sessions = MutableStateFlow<CompanionSession?>(null)
        withController(AppState(companionInstalled = true, dockOpenMode = DockOpenMode.OVERLAY), sessions) { fixture, controller ->
            controller.observeConnection()
            val daemon = fixture.attachReady(1)
            val removal = async(start = CoroutineStart.UNDISPATCHED) { controller.remove() }
            daemon.next(Methods.CompanionRemove).success(Methods.CompanionRemove, CompanionRemoveResult(emptyList()))
            sessions.value = CompanionSession(1L, false)
            assertEquals(CompanionRemovalCompletion.Removed, removal.await())
            yield()
            assertFalse(savedState().companionInstalled)
            assertEquals(DockOpenMode.OVERLAY, savedState().dockOpenMode)
        }
    }

    @Test
    fun `a fast reconnect after confirmed removal reconfirms installation and keeps Home off`() {
        val sessions = MutableStateFlow<CompanionSession?>(CompanionSession(1L, false))
        val reconfirmed = CompletableDeferred<Unit>()
        val initial = AppState(companionInstalled = true, dockOpenMode = DockOpenMode.HOME)
        withController(
            initial,
            sessions,
            onPublish = { if (it.companionInstalled && it.dockOpenMode == DockOpenMode.OFF) reconfirmed.complete(Unit) },
        ) { fixture, controller ->
            controller.observeConnection()
            yield()
            val daemon = fixture.attachReady(1)
            controller.completeRemoval(daemon)
            assertFalse(savedState().companionInstalled)
            assertEquals(DockOpenMode.OFF, savedState().dockOpenMode)

            sessions.value = null
            sessions.value = CompanionSession(2L, false)
            reconfirmed.await()
            assertTrue(savedState().companionInstalled)
            assertEquals(DockOpenMode.OFF, savedState().dockOpenMode)
        }
    }

    @Test
    fun `live Companion confirms installation without changing setup intent and disconnect keeps the record`() {
        val sessions = MutableStateFlow<CompanionSession?>(CompanionSession(1L, false))
        val installed = CompletableDeferred<Unit>()
        val initial = AppState(companionSetupIntent = CompanionSetupIntent.MANUAL_ONLY)
        withController(
            initial,
            sessions,
            onPublish = { if (it.companionInstalled) installed.complete(Unit) },
        ) { _, controller ->
            controller.observeConnection()
            installed.await()
            assertEquals(CompanionSetupIntent.MANUAL_ONLY, savedIntent())
            assertTrue(savedState().companionInstalled)

            sessions.value = null
            yield()
            assertTrue(savedState().companionInstalled)
        }
    }

    @Test
    fun `the same live Companion confirms installation when record writes recover`() {
        val sessions = MutableStateFlow<CompanionSession?>(CompanionSession(1L, false))
        val errors = mutableListOf<String>()
        val published = mutableListOf<AppState>()
        val initial = AppState(
            companionSetupIntent = CompanionSetupIntent.MANUAL_ONLY,
            dockOpenMode = DockOpenMode.OVERLAY,
        )
        withController(
            initial,
            sessions,
            onPublish = { published += it },
            onError = { errors += it },
        ) { _, controller ->
            val blocker = blockRecordWrites()
            controller.observeConnection()
            runCurrent()
            assertEquals(initial, savedState())
            assertTrue(errors.single().startsWith("保存域外 Companion 安装状态失败："))

            // A binding change on the same peer must leave the scheduled write retry intact.
            sessions.value = CompanionSession(1L, true)
            runCurrent()
            assertEquals(1, errors.size)

            // The empty temp directory blocks the next write, then the store can remove it.
            val tempDirectory = checkNotNull(blocker.parentFile)
            Files.delete(blocker.toPath())
            advanceTimeBy(4_999)
            runCurrent()
            assertTrue(tempDirectory.isDirectory)
            advanceTimeBy(1)
            runCurrent()
            assertFalse(tempDirectory.exists())
            assertEquals(initial, savedState())
            assertEquals(listOf(initial), published)

            advanceTimeBy(5_000)
            runCurrent()
            val confirmed = initial.copy(companionInstalled = true)
            assertEquals(confirmed, savedState())
            assertEquals(listOf(initial, confirmed), published)
            assertEquals(1, errors.size)
        }
    }

    @Test
    fun `disconnect cancels a pending installation record retry`() {
        val sessions = MutableStateFlow<CompanionSession?>(CompanionSession(1L, false))
        val errors = mutableListOf<String>()
        withController(sessions = sessions, onError = { errors += it }) { _, controller ->
            val blocker = blockRecordWrites()
            controller.observeConnection()
            runCurrent()
            assertEquals(1, errors.size)

            val disconnectedAt = currentTime
            sessions.value = null
            unblockRecordWrites(blocker)
            advanceUntilIdle()
            assertEquals(disconnectedAt, currentTime)
            assertFalse(savedState().companionInstalled)
            assertEquals(1, errors.size)
        }
    }

    @Test
    fun `confirmed removal invalidates a pending retry from the removed Companion`() {
        val sessions = MutableStateFlow<CompanionSession?>(CompanionSession(1L, false))
        val errors = mutableListOf<String>()
        withController(sessions = sessions, onError = { errors += it }) { fixture, controller ->
            val daemon = fixture.attachReady(1)
            val blocker = blockRecordWrites()
            controller.observeConnection()
            runCurrent()
            assertEquals(1, errors.size)
            unblockRecordWrites(blocker)

            controller.completeRemoval(daemon)
            advanceTimeBy(5_000)
            runCurrent()
            assertFalse(savedState().companionInstalled)
            assertEquals(1, errors.size)
            assertTrue(daemon.calls.tryReceive().isFailure)
        }
    }

    @Test
    fun `confirmed removal resets Home when the record write recovers`() {
        val sessions = MutableStateFlow<CompanionSession?>(CompanionSession(1L, false))
        val installed = AppState(
            companionInstalled = true,
            dockOpenMode = DockOpenMode.HOME,
            vpnWanted = false,
            appListBlocklist = listOf("com.example.blocked"),
        )
        withController(installed, sessions) { fixture, controller ->
            controller.observeConnection()
            val daemon = fixture.attachReady(1)
            val removal = async(start = CoroutineStart.UNDISPATCHED) { controller.remove() }
            val call = daemon.next(Methods.CompanionRemove)
            val blocker = blockRecordWrites()
            call.success(Methods.CompanionRemove, CompanionRemoveResult(emptyList()))
            runCurrent()

            advanceTimeBy(1_000)
            runCurrent()
            val manualOnly = installed.copy(companionSetupIntent = CompanionSetupIntent.MANUAL_ONLY)
            assertEquals(manualOnly, savedState())
            assertEquals(CompanionOperation.REMOVE, controller.operation.value)

            unblockRecordWrites(blocker)
            sessions.value = CompanionSession(1L, true)
            advanceTimeBy(1_000)
            runCurrent()
            assertTrue(removal.isCompleted)
            assertEquals(CompanionRemovalCompletion.Removed, removal.await())
            assertEquals(manualOnly.copy(companionInstalled = false, dockOpenMode = DockOpenMode.OFF), savedState())
            assertNull(controller.operation.value)
            assertTrue(daemon.calls.tryReceive().isFailure)
        }
    }

    @Test
    fun `a new peer observed during a removal record retry confirms installation after it disconnects`() {
        val sessions = MutableStateFlow<CompanionSession?>(CompanionSession(1L, false))
        val installed = AppState(companionInstalled = true, dockOpenMode = DockOpenMode.HOME)
        withController(installed, sessions) { fixture, controller ->
            controller.observeConnection()
            val daemon = fixture.attachReady(1)
            val removal = async(start = CoroutineStart.UNDISPATCHED) { controller.remove() }
            val call = daemon.next(Methods.CompanionRemove)
            val blocker = blockRecordWrites()
            call.success(Methods.CompanionRemove, CompanionRemoveResult(emptyList()))
            runCurrent()
            assertEquals(CompanionOperation.REMOVE, controller.operation.value)

            sessions.value = CompanionSession(2L, false)
            runCurrent()
            sessions.value = null
            runCurrent()
            unblockRecordWrites(blocker)

            advanceTimeBy(1_000)
            runCurrent()
            assertTrue(removal.isCompleted)
            assertEquals(CompanionRemovalCompletion.Removed, removal.await())
            assertEquals(
                installed.copy(companionSetupIntent = CompanionSetupIntent.MANUAL_ONLY, dockOpenMode = DockOpenMode.OFF),
                savedState(),
            )
            assertNull(controller.operation.value)
            assertTrue(daemon.calls.tryReceive().isFailure)
        }
    }

    @Test
    fun `confirmed removal stays reserved until persistent record write failure is reported`() {
        val installed = AppState(companionInstalled = true, dockOpenMode = DockOpenMode.HOME)
        val published = mutableListOf<AppState>()
        withController(installed, onPublish = { published += it }) { fixture, controller ->
            val daemon = fixture.attachReady(1)
            val removal = async(start = CoroutineStart.UNDISPATCHED) { controller.remove() }
            val call = daemon.next(Methods.CompanionRemove)
            blockRecordWrites()
            call.success(Methods.CompanionRemove, CompanionRemoveResult(emptyList()))
            advanceTimeBy(1_999)
            runCurrent()
            assertFalse(removal.isCompleted)
            assertEquals(CompanionOperation.REMOVE, controller.operation.value)
            assertEquals(CompanionSetupCompletion.Failed("域外 Companion 移除正在进行，请在移除结束后重试设置"), controller.retry())
            val duplicate = controller.remove() as CompanionRemovalCompletion.Failed
            assertEquals(ErrorCode.UNAVAILABLE, (duplicate.failure as RpcException).code)

            advanceTimeBy(1)
            runCurrent()
            assertTrue(removal.isCompleted)
            val result = removal.await() as CompanionRemovalCompletion.RemovedWithUnsavedRecord
            assertTrue(result.failure.cause is IOException)
            val manualOnly = installed.copy(companionSetupIntent = CompanionSetupIntent.MANUAL_ONLY)
            assertEquals(manualOnly, savedState())
            assertEquals(listOf(installed, manualOnly), published)
            assertNull(controller.operation.value)
            assertTrue(daemon.calls.tryReceive().isFailure)
        }
    }

    @Test
    fun `session replacement keeps the original removal reserved until its reply settles`() =
        withController { fixture, controller ->
            val original = fixture.attachReady(1)
            val removal = async(start = CoroutineStart.UNDISPATCHED) { controller.remove() }
            val oldCall = original.next(Methods.CompanionRemove)
            val replacement = fixture.attachReady(2)

            assertEquals(CompanionOperation.REMOVE, controller.operation.value)
            assertEquals(CompanionSetupCompletion.Failed("域外 Companion 移除正在进行，请在移除结束后重试设置"), controller.retry())
            assertTrue(replacement.calls.tryReceive().isFailure)
            oldCall.success(Methods.CompanionRemove, CompanionRemoveResult(emptyList()))
            val failure = removal.await() as CompanionRemovalCompletion.Failed
            assertEquals(ErrorCode.DISCONNECTED, (failure.failure as RpcException).code)
            assertTrue(failure.unconfirmed)
            assertNull(controller.operation.value)
            assertEquals(CompanionSetupIntent.MANUAL_ONLY, savedIntent())

            controller.completeRemoval(replacement)
        }

    @Test
    fun `failed intent save prevents dispatch and allows another removal after recovery`() =
        withController { fixture, controller ->
            val daemon = fixture.attachReady(1)
            val blocker = temp.newFolder("${AppStateStore.FILE_NAME}.tmp")

            val failure = controller.remove() as CompanionRemovalCompletion.Failed
            assertTrue(failure.failure is IllegalStateException)
            assertFalse(failure.unconfirmed)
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
        initial: AppState = AppState(),
        sessions: MutableStateFlow<CompanionSession?> = MutableStateFlow(null),
        onPublish: (AppState) -> Unit = {},
        onError: (String) -> Unit = { error(it) },
        readSharing: () -> PrimarySharingView = { PrimarySharingView.Inactive },
        lastSessionId: () -> Long = { 0L },
        test: suspend TestScope.(PrimaryDaemonFixture, PrimaryCompanionSetup) -> Unit,
    ) = runTest(timeout = 5.seconds) {
        val appScope = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext.job))
        try {
            val fixture = PrimaryDaemonFixture(appScope)
            val store = AppStateStore(stateFile)
            store.loadOrSeed(initial)
            val record = fixture.startRecord(store, onPublish)
            val controller = PrimaryCompanionSetup(
                appScope, record, fixture.session, sessions,
                reportError = { message, _ -> onError(message) },
                readSharing = readSharing,
                lastSessionId = lastSessionId,
            )
            fixture.onReady = controller::onDaemonReady
            test(fixture, controller)
        } finally {
            appScope.cancel()
        }
    }

    private fun blockRecordWrites(): File =
        temp.newFolder("${AppStateStore.FILE_NAME}.tmp").resolve("blocker").apply { writeText("blocked") }

    private fun unblockRecordWrites(blocker: File) {
        Files.delete(blocker.toPath())
        Files.delete(checkNotNull(blocker.parentFile).toPath())
    }

    private fun savedState(): AppState = AppStateCodec.decode(stateFile.readText())

    private fun savedIntent(): CompanionSetupIntent = savedState().companionSetupIntent

    private fun failedSetup(installationConfirmed: Boolean) = CompanionSetupResult(
        listOf(CompanionSetupFailure(RpcError(ErrorCode.INTERNAL, "post-install write failed"))),
        installationConfirmed,
    )

    private fun TestScope.observeConnectionOffers(controller: PrimaryCompanionSetup): List<PrimarySharingView> {
        val offers = mutableListOf<PrimarySharingView>()
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            controller.automaticConnectionOffers { true }.collect { sharing ->
                assertNull(controller.operation.value)
                offers += sharing
            }
        }
        return offers
    }

    private suspend fun PrimaryCompanionSetup.completeRemoval(daemon: FakeDaemon) = coroutineScope {
        val removal = async(start = CoroutineStart.UNDISPATCHED) { remove() }
        daemon.next(Methods.CompanionRemove).success(Methods.CompanionRemove, CompanionRemoveResult(emptyList()))
        assertEquals(CompanionRemovalCompletion.Removed, removal.await())
        assertNull(operation.value)
        assertEquals(CompanionSetupIntent.MANUAL_ONLY, savedIntent())
    }

    private companion object {
        const val SETUP_FAILURE_MESSAGE = "域外 Companion 设置未完成，1 项失败：INTERNAL：post-install write failed"
    }
}
