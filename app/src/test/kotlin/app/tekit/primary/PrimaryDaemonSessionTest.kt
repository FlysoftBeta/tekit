package app.tekit.primary

import android.os.IBinder
import app.tekit.BuildConfig
import app.tekit.ipc.DaemonRegistry.Attachment
import app.tekit.bridge.IDaemonCallback
import app.tekit.bridge.IDaemonService
import app.tekit.primary.apps.LocalApk
import app.tekit.primary.apps.ManagedApps
import app.tekit.primary.apps.toMdmRow
import app.tekit.protocol.CompanionSetupFailure
import app.tekit.protocol.CompanionSetupResult
import app.tekit.protocol.DaemonState
import app.tekit.protocol.DaemonStatus
import app.tekit.protocol.DevicePolicy
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Frame
import app.tekit.protocol.FrameCodec
import app.tekit.protocol.HelloResult
import app.tekit.protocol.MdmApp
import app.tekit.protocol.MdmApps
import app.tekit.protocol.Method
import app.tekit.protocol.Methods
import app.tekit.protocol.PermissionSnapshot
import app.tekit.protocol.RecentTasks
import app.tekit.protocol.RpcError
import app.tekit.protocol.RpcException
import app.tekit.protocol.TaskParams
import app.tekit.protocol.encodeJson
import app.tekit.state.AppState
import app.tekit.state.AppStateCodec
import app.tekit.state.AppStateStore
import app.tekit.state.CompanionSetupIntent
import app.tekit.state.InstallClaim
import java.lang.reflect.Proxy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PrimaryDaemonSessionTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun waitsForPolicyAndPermissionsAndCanRetryFailure() = withSession { fixture ->
        val daemon = FakeDaemon()
        val attachment = fixture.attach(daemon, 1)
        daemon.answerIdentity()
        val policy = daemon.next(Methods.SystemPolicy)
        assertFalse(fixture.session.client.isAvailable())
        assertNull(fixture.session.readyDockTasks())
        policy.success(Methods.SystemPolicy, Unit)
        val permissions = daemon.next(Methods.SystemPermissions)
        assertFalse(fixture.session.client.isAvailable())
        permissions.fail(ErrorCode.INTERNAL)
        fixture.session.state.filterIsInstance<PrimaryDaemonSession.State.Failed>().first()
        assertFalse(fixture.session.client.isAvailable())
        assertTrue(fixture.ready.isEmpty())

        val retry = fixture.session.refresh()
        daemon.completeHandshake()
        retry?.join()
        assertSame(attachment, fixture.session.readyAttachment())
        assertEquals(attachment.generation, fixture.session.readyDockTasks()?.generation)
        assertEquals(listOf(attachment), fixture.ready)
    }

    @Test
    fun versionMismatchAndUnreadableStateNeverSendPolicy() = withSession { fixture ->
        val daemon = FakeDaemon()
        fixture.attach(daemon, 1)
        daemon.next(Methods.SystemHello).success(Methods.SystemHello, hello(version = 0))
        fixture.session.state.filterIsInstance<PrimaryDaemonSession.State.Failed>().first()
        assertTrue(daemon.calls.tryReceive().isFailure)

        val badStatus = fixture.session.retry()
        daemon.next(Methods.SystemHello).success(Methods.SystemHello, hello())
        daemon.next(Methods.SystemStatus).success(
            Methods.SystemStatus,
            DaemonStatus(123, 1000, DaemonState.SERVING, 0, 1010001, true, true, null),
        )
        badStatus?.join()
        assertTrue(daemon.calls.tryReceive().isFailure)
        assertFalse(fixture.session.client.isAvailable())

        fixture.policy = null
        val retry = fixture.session.retry()
        daemon.answerIdentity()
        retry?.join()
        assertTrue(daemon.calls.tryReceive().isFailure)
        assertTrue(fixture.ready.isEmpty())
        assertFalse(fixture.session.client.isAvailable())
    }

    @Test
    fun lateHandshakeAndBusinessRepliesCannotReviveAnEarlierAttachment() = withSession { fixture ->
        val daemonA = FakeDaemon()
        val daemonB = FakeDaemon()
        val firstA = fixture.attach(daemonA, 1)
        daemonA.completeHandshake()
        fixture.session.state.filterIsInstance<PrimaryDaemonSession.State.Ready>().first()
        val oldClient = fixture.session.clientFor(firstA)
        coroutineScope {
            val business = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { oldClient.call(Methods.SystemHello, Unit) }
            }
            val oldReply = daemonA.next(Methods.SystemHello)
            val b = fixture.attach(daemonB, 2)
            val bReply = daemonB.next(Methods.SystemHello)
            val newA = fixture.attach(daemonA, 3)
            bReply.success(Methods.SystemHello, hello())
            oldReply.success(Methods.SystemHello, hello())
            assertEquals(ErrorCode.DISCONNECTED, (business.await().exceptionOrNull() as RpcException).code)
            assertFalse(oldClient.isAvailable())
            daemonA.completeHandshake()
            val ready = fixture.session.state.filterIsInstance<PrimaryDaemonSession.State.Ready>().first()
            assertSame(newA, ready.session)
            assertFalse(fixture.ready.contains(b))
            assertTrue(daemonB.calls.tryReceive().isFailure)
        }
    }

    @Test
    fun stopReportsCurrentFailureAndMarksTheAttachmentStoppingAfterSuccess() = withSession { fixture ->
        val daemon = FakeDaemon()
        val attachment = fixture.attach(daemon, 1)
        daemon.completeHandshake()
        val ready = fixture.session.state.filterIsInstance<PrimaryDaemonSession.State.Ready>().first()
        val errors = mutableListOf<Pair<String, Attachment>>()
        coroutineScope {
            val failed = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { fixture.session.stop { message, session -> errors += message to session } }
            }
            daemon.next(Methods.SystemStop).fail(ErrorCode.INTERNAL)
            assertEquals(ErrorCode.INTERNAL, (failed.await().exceptionOrNull() as RpcException).code)
            assertTrue(errors.single().first.contains("INTERNAL"))
            assertSame(attachment, errors.single().second)
            assertSame(ready, fixture.session.current)

            val stop = async(start = CoroutineStart.UNDISPATCHED) {
                fixture.session.stop { message, _ -> error(message) }
            }
            val reply = daemon.next(Methods.SystemStop)
            assertSame(ready, fixture.session.current)
            reply.success(Methods.SystemStop, Unit)
            stop.await()
            val stopping = fixture.session.current as PrimaryDaemonSession.State.Stopping
            assertSame(attachment, stopping.attachment)
            assertNull(fixture.session.readyAttachment())
        }
    }

    @Test
    fun stopFailureFromAReplacedAttachmentOnlyReachesTheCaller() = withSession { fixture ->
        val daemon = FakeDaemon()
        fixture.attach(daemon, 1)
        daemon.completeHandshake()
        fixture.session.state.filterIsInstance<PrimaryDaemonSession.State.Ready>().first()
        val errors = mutableListOf<String>()
        coroutineScope {
            val stop = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { fixture.session.stop { message, _ -> errors += message } }
            }
            val reply = daemon.next(Methods.SystemStop)
            val replacement = FakeDaemon()
            val attachment = fixture.attach(replacement, 2)
            replacement.completeHandshake()
            val ready = fixture.session.state.filterIsInstance<PrimaryDaemonSession.State.Ready>()
                .first { it.session === attachment }

            reply.fail(ErrorCode.INTERNAL)
            assertEquals(ErrorCode.DISCONNECTED, (stop.await().exceptionOrNull() as RpcException).code)
            assertTrue(errors.isEmpty())
            assertSame(ready, fixture.session.current)
            assertTrue(replacement.calls.tryReceive().isFailure)
        }
    }

    @Test
    fun dockTaskOperationsAndRepliesStayOnTheirOriginalAttachment() = withSession { fixture ->
        val daemon = FakeDaemon()
        fixture.attach(daemon, 1)
        daemon.completeHandshake()
        fixture.session.state.filterIsInstance<PrimaryDaemonSession.State.Ready>().first()
        val oldTasks = checkNotNull(fixture.session.readyDockTasks())

        coroutineScope {
            val recents = async(start = CoroutineStart.UNDISPATCHED) { runCatching { oldTasks.recentTasks() } }
            val oldRecents = daemon.next(Methods.TasksRecent)
            val start = async(start = CoroutineStart.UNDISPATCHED) { runCatching { oldTasks.startTask(43) } }
            val oldStart = daemon.next(Methods.TasksStart)

            // Attaching the same Binder again gives it a new generation.
            val replacement = fixture.attach(daemon, 2)
            assertNull(fixture.session.readyDockTasks())
            daemon.completeHandshake()
            fixture.session.state.filterIsInstance<PrimaryDaemonSession.State.Ready>().first { it.session === replacement }
            val newTasks = checkNotNull(fixture.session.readyDockTasks())

            oldRecents.success(Methods.TasksRecent, RecentTasks(emptyList()))
            oldStart.fail(ErrorCode.NOT_FOUND)
            assertEquals(ErrorCode.DISCONNECTED, (recents.await().exceptionOrNull() as RpcException).code)
            assertEquals(ErrorCode.DISCONNECTED, (start.await().exceptionOrNull() as RpcException).code)

            val remove = runCatching { oldTasks.removeTask(43) }
            assertEquals(ErrorCode.UNAVAILABLE, (remove.exceptionOrNull() as RpcException).code)
            assertNull(oldTasks.openTaskSnapshot(43))
            assertTrue(daemon.calls.tryReceive().isFailure)

            val removeCurrent = async(start = CoroutineStart.UNDISPATCHED) { newTasks.removeTask(43) }
            val removal = daemon.next(Methods.TasksRemove)
            assertEquals(encodeJson(Methods.TasksRemove.params, TaskParams(43)).toString(), removal.params)
            removal.success(Methods.TasksRemove, Unit)
            removeCurrent.await()
        }
    }

    @Test
    fun queuedPolicyWritesReadTheLatestCommittedIntent() = withSession { fixture ->
        val daemon = FakeDaemon()
        fixture.attach(daemon, 1)
        daemon.completeHandshake()
        fixture.session.state.filterIsInstance<PrimaryDaemonSession.State.Ready>().first()
        coroutineScope {
            val first = async(start = CoroutineStart.UNDISPATCHED) { fixture.session.pushPolicy() }
            val blocked = daemon.next(Methods.SystemPolicy)
            val pending = async(start = CoroutineStart.UNDISPATCHED) { fixture.session.pushPolicy() }
            val latest = POLICY.copy(usbDebugging = true, allowBluetooth = true)
            fixture.policy = latest
            blocked.success(Methods.SystemPolicy, Unit)
            val next = daemon.next(Methods.SystemPolicy)
            assertEquals(encodeJson(Methods.SystemPolicy.params, latest).toString(), next.params)
            next.success(Methods.SystemPolicy, Unit)
            first.await()
            pending.await()
        }
    }

    @Test
    fun refreshingReadySessionKeepsAnInFlightCompanionSetupValid() = withSession { fixture ->
        val file = temp.root.resolve(AppStateStore.FILE_NAME)
        val setupSettled = CompletableDeferred<Unit>()
        val record = fixture.startRecord(AppStateStore(file)) { state ->
            if (state.companionSetupIntent == CompanionSetupIntent.DONE) setupSettled.complete(Unit)
        }
        val setup = PrimaryCompanionSetup(fixture.scope, record, fixture.session) { message, _ -> error(message) }
        fixture.onReady = setup::onDaemonReady
        val daemon = FakeDaemon()
        val attachment = fixture.attach(daemon, 1)
        daemon.completeHandshake()
        val setupCall = daemon.next(Methods.CompanionSetup)

        val refresh = checkNotNull(fixture.session.refresh())
        val statusCall = daemon.next(Methods.SystemStatus)
        assertSame(attachment, fixture.session.readyAttachment())
        assertSame(refresh, fixture.session.refresh())
        setupCall.success(Methods.CompanionSetup, CompanionSetupResult(emptyList()))
        setupSettled.await()
        assertEquals(CompanionSetupIntent.DONE, AppStateCodec.decode(file.readText()).companionSetupIntent)

        val status = DaemonStatus(321, 1000, DaemonState.SERVING, BuildConfig.VERSION_CODE, 1010001, true, true, null)
        val permissions = PermissionSnapshot(false, true, false, true)
        statusCall.success(Methods.SystemStatus, status)
        daemon.next(Methods.SystemPermissions).success(Methods.SystemPermissions, permissions)
        refresh.join()
        val ready = fixture.session.current as PrimaryDaemonSession.State.Ready
        assertSame(attachment, ready.session)
        assertEquals(status, ready.status)
        assertEquals(permissions, ready.permissions)
        assertEquals(listOf(attachment), fixture.ready)
        assertTrue(daemon.calls.tryReceive().isFailure)
    }

    @Test
    fun refreshFailureKeepsReadinessAndLateRefreshCannotReplaceNewStatus() = withSession { fixture ->
        val daemon = FakeDaemon()
        val first = fixture.attach(daemon, 1)
        daemon.completeHandshake()
        fixture.session.state.filterIsInstance<PrimaryDaemonSession.State.Ready>().first()

        val failed = checkNotNull(fixture.session.refresh())
        daemon.next(Methods.SystemStatus).fail(ErrorCode.INTERNAL)
        failed.join()
        val readyAfterFailure = fixture.session.current as PrimaryDaemonSession.State.Ready
        assertSame(first, readyAfterFailure.session)
        assertTrue(readyAfterFailure.readback.error?.contains("INTERNAL") == true)

        val stale = checkNotNull(fixture.session.refresh())
        val staleStatus = DaemonStatus(
            321, 1000, DaemonState.SERVING, BuildConfig.VERSION_CODE, 1010001, true, true, null,
        )
        daemon.next(Methods.SystemStatus).success(Methods.SystemStatus, staleStatus)
        val late = daemon.next(Methods.SystemPermissions)
        val nextDaemon = FakeDaemon()
        val next = fixture.attach(nextDaemon, 2)
        nextDaemon.completeHandshake()
        val ready = fixture.session.state.filterIsInstance<PrimaryDaemonSession.State.Ready>()
            .first { it.session === next }
        late.success(Methods.SystemPermissions, PermissionSnapshot(false, false, false, false))
        stale.join()
        assertSame(ready, fixture.session.current)
        assertEquals(123, ready.status.pid)
        assertEquals(PermissionSnapshot(true, true, true, true), ready.permissions)
    }

    @Test
    fun refreshAndRepairWaitForEachOthersReadbackOnTheSameAttachment() = withSession { fixture ->
        val daemon = FakeDaemon()
        val attachment = fixture.attach(daemon, 1)
        assertNull(fixture.session.repairPermissions())
        daemon.completeHandshake()
        fixture.session.state.filterIsInstance<PrimaryDaemonSession.State.Ready>().first()

        val refresh = checkNotNull(fixture.session.refresh())
        val status = DaemonStatus(
            321, 1000, DaemonState.SERVING, BuildConfig.VERSION_CODE, 1010001, true, true, "status error",
        )
        daemon.next(Methods.SystemStatus).success(Methods.SystemStatus, status)
        val refreshReply = daemon.next(Methods.SystemPermissions)
        val repair = checkNotNull(fixture.session.repairPermissions())
        yield()
        assertTrue(daemon.calls.tryReceive().isFailure)

        val refreshed = PermissionSnapshot(false, false, false, false)
        refreshReply.success(Methods.SystemPermissions, refreshed)
        val repairReply = daemon.next(Methods.SystemRepair)
        refresh.join()
        val afterRefresh = fixture.session.current as PrimaryDaemonSession.State.Ready
        assertEquals(refreshed, afterRefresh.permissions)
        assertEquals("status error", afterRefresh.readback.error)

        val repaired = PermissionSnapshot(true, true, false, false)
        repairReply.success(Methods.SystemRepair, repaired)
        repair.join()
        val afterRepair = fixture.session.current as PrimaryDaemonSession.State.Ready
        assertSame(attachment, afterRepair.session)
        assertEquals(status, afterRepair.status)
        assertEquals(repaired, afterRepair.permissions)
        assertNull(afterRepair.readback.error)

        val failedRepair = checkNotNull(fixture.session.repairPermissions())
        val failedReply = daemon.next(Methods.SystemRepair)
        val nextRefresh = checkNotNull(fixture.session.refresh())
        yield()
        assertTrue(daemon.calls.tryReceive().isFailure)

        failedReply.fail(ErrorCode.INTERNAL)
        val statusReply = daemon.next(Methods.SystemStatus)
        failedRepair.join()
        val afterFailure = fixture.session.current as PrimaryDaemonSession.State.Ready
        assertEquals(repaired, afterFailure.permissions)
        assertTrue(afterFailure.readback.error?.contains("INTERNAL") == true)

        statusReply.success(Methods.SystemStatus, status.copy(lastError = null))
        daemon.next(Methods.SystemPermissions).success(Methods.SystemPermissions, refreshed)
        nextRefresh.join()
        val afterNextRefresh = fixture.session.current as PrimaryDaemonSession.State.Ready
        assertEquals(refreshed, afterNextRefresh.permissions)
        assertNull(afterNextRefresh.readback.error)
    }

    @Test
    fun replacementCanRepairBeforeAnEarlierAttachmentReplies() = withSession { fixture ->
        val daemon = FakeDaemon()
        fixture.attach(daemon, 1)
        daemon.completeHandshake()
        fixture.session.state.filterIsInstance<PrimaryDaemonSession.State.Ready>().first()
        val repair = checkNotNull(fixture.session.repairPermissions())
        val lateReply = daemon.next(Methods.SystemRepair)

        val replacement = FakeDaemon()
        val attachment = fixture.attach(replacement, 2)
        replacement.completeHandshake()
        fixture.session.state.filterIsInstance<PrimaryDaemonSession.State.Ready>().first { it.session === attachment }
        val nextRepair = checkNotNull(fixture.session.repairPermissions())
        val permissions = PermissionSnapshot(true, false, false, true)
        replacement.next(Methods.SystemRepair).success(Methods.SystemRepair, permissions)
        nextRepair.join()
        val repaired = fixture.session.current as PrimaryDaemonSession.State.Ready
        assertEquals(permissions, repaired.permissions)
        assertNull(repaired.readback.error)

        lateReply.success(Methods.SystemRepair, PermissionSnapshot(false, false, false, false))
        repair.join()
        assertSame(repaired, fixture.session.current)
    }

    @Test
    fun explicitSetupRequiresReadinessAndReturnsItsOwnOutcome() = withSession { fixture ->
        val file = temp.root.resolve(AppStateStore.FILE_NAME)
        val store = AppStateStore(file)
        store.loadOrSeed(AppState(companionSetupIntent = CompanionSetupIntent.MANUAL_ONLY))
        val record = fixture.startRecord(store)
        val setup = PrimaryCompanionSetup(fixture.scope, record, fixture.session) { message, _ -> error(message) }
        fixture.onReady = setup::onDaemonReady
        val daemon = FakeDaemon()
        fixture.attach(daemon, 1)
        daemon.answerIdentity()
        val policy = daemon.next(Methods.SystemPolicy)
        assertEquals(NEEDS_DAEMON, setup.retry())
        assertEquals(CompanionSetupIntent.MANUAL_ONLY, record.state.companionSetupIntent)
        policy.success(Methods.SystemPolicy, Unit)
        daemon.next(Methods.SystemPermissions).success(Methods.SystemPermissions, PermissionSnapshot(true, true, true, true))
        fixture.session.state.filterIsInstance<PrimaryDaemonSession.State.Ready>().first()

        coroutineScope {
            val failed = async(start = CoroutineStart.UNDISPATCHED) { setup.retry() }
            val firstCall = daemon.next(Methods.CompanionSetup)
            assertFalse(failed.isCompleted)
            assertEquals(CompanionSetupIntent.PENDING, AppStateCodec.decode(file.readText()).companionSetupIntent)
            val missingManagement = RpcError(ErrorCode.UNAVAILABLE, "management is unavailable")
            firstCall.success(
                Methods.CompanionSetup,
                CompanionSetupResult(listOf(CompanionSetupFailure(missingManagement))),
            )
            assertEquals("域外 Companion 设置未完成，1 项失败：UNAVAILABLE：management is unavailable", failed.await())
            assertEquals(CompanionSetupIntent.PENDING, record.state.companionSetupIntent)

            val replacement = FakeDaemon()
            val attachment = fixture.attach(replacement, 2)
            replacement.completeHandshake()
            fixture.session.state.filterIsInstance<PrimaryDaemonSession.State.Ready>().first { it.session === attachment }
            assertTrue(replacement.calls.tryReceive().isFailure)

            val completed = async(start = CoroutineStart.UNDISPATCHED) { setup.retry() }
            replacement.next(Methods.CompanionSetup).success(Methods.CompanionSetup, CompanionSetupResult(emptyList()))
            assertNull(completed.await())
            assertEquals(CompanionSetupIntent.DONE, AppStateCodec.decode(file.readText()).companionSetupIntent)
            assertTrue(replacement.calls.tryReceive().isFailure)
        }
    }

    @Test
    fun explicitSetupKeepsPendingWhenTheReplyBelongsToAReplacedAttachment() = withSession { fixture ->
        val file = temp.root.resolve(AppStateStore.FILE_NAME)
        val store = AppStateStore(file)
        store.loadOrSeed(AppState(companionSetupIntent = CompanionSetupIntent.DONE))
        val record = fixture.startRecord(store)
        val setup = PrimaryCompanionSetup(fixture.scope, record, fixture.session) { message, _ -> error(message) }
        val daemon = FakeDaemon()
        fixture.attach(daemon, 1)
        daemon.completeHandshake()
        fixture.session.state.filterIsInstance<PrimaryDaemonSession.State.Ready>().first()

        coroutineScope {
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { setup.retry() }
            val late = daemon.next(Methods.CompanionSetup)
            val replacement = FakeDaemon()
            val attachment = fixture.attach(replacement, 2)
            replacement.completeHandshake()
            fixture.session.state.filterIsInstance<PrimaryDaemonSession.State.Ready>().first { it.session === attachment }
            late.success(Methods.CompanionSetup, CompanionSetupResult(emptyList()))
            assertTrue(waiting.await()?.contains("the daemon attachment has changed") == true)
            assertEquals(CompanionSetupIntent.PENDING, AppStateCodec.decode(file.readText()).companionSetupIntent)
        }
    }

    @Test
    fun explicitSetupReportsFailureToSaveDone() = withSession { fixture ->
        val file = temp.root.resolve(AppStateStore.FILE_NAME)
        val store = AppStateStore(file)
        store.loadOrSeed(AppState(companionSetupIntent = CompanionSetupIntent.DONE))
        val record = fixture.startRecord(store)
        val setup = PrimaryCompanionSetup(fixture.scope, record, fixture.session) { message, _ -> error(message) }
        val daemon = FakeDaemon()
        fixture.attach(daemon, 1)
        daemon.completeHandshake()
        fixture.session.state.filterIsInstance<PrimaryDaemonSession.State.Ready>().first()

        coroutineScope {
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { setup.retry() }
            val call = daemon.next(Methods.CompanionSetup)
            temp.newFolder("${file.name}.tmp")
            call.success(Methods.CompanionSetup, CompanionSetupResult(emptyList()))
            assertTrue(waiting.await()?.startsWith("保存状态失败：") == true)
            assertEquals(CompanionSetupIntent.PENDING, AppStateCodec.decode(file.readText()).companionSetupIntent)
        }
    }

    @Test
    fun removalIntentSurvivesASuccessfulSetupAlreadyInFlight() = withSession { fixture ->
        val file = temp.root.resolve(AppStateStore.FILE_NAME)
        val record = fixture.startRecord(AppStateStore(file))
        val setup = PrimaryCompanionSetup(fixture.scope, record, fixture.session) { message, _ -> error(message) }
        fixture.onReady = setup::onDaemonReady
        val daemon = FakeDaemon()
        fixture.attach(daemon, 1)
        daemon.answerIdentity()
        daemon.next(Methods.SystemPolicy).success(Methods.SystemPolicy, Unit)
        val permissions = daemon.next(Methods.SystemPermissions)
        assertTrue(daemon.calls.tryReceive().isFailure)
        permissions.success(Methods.SystemPermissions, PermissionSnapshot(true, true, true, true))
        val setupCall = daemon.next(Methods.CompanionSetup)

        assertEquals("域外 Companion 设置正在进行", setup.retry())
        val failure = runCatching { setup.remove() }.exceptionOrNull() as RpcException
        assertEquals(ErrorCode.UNAVAILABLE, failure.code)
        assertEquals(CompanionSetupIntent.MANUAL_ONLY, AppStateCodec.decode(file.readText()).companionSetupIntent)
        assertTrue(daemon.calls.tryReceive().isFailure)

        setupCall.success(Methods.CompanionSetup, CompanionSetupResult(emptyList()))
        // The fixture scope runs on one event loop. Yield to the awakened setup after its reply.
        yield()
        assertEquals(CompanionSetupIntent.MANUAL_ONLY, AppStateCodec.decode(file.readText()).companionSetupIntent)
    }

    @Test
    fun catalogueSettlesClaimsOnlyFromTheReadySession() = withSession { fixture ->
        val file = temp.root.resolve(AppStateStore.FILE_NAME)
        val store = AppStateStore(file)
        val packageName = "example.outside"
        val claim = InstallClaim(packageName, 7, 1L)
        val saved = store.loadOrSeed(AppState(mdmScope = listOf(packageName), installClaims = listOf(claim))).state
        val record = fixture.startRecord(store)
        var vpnRefreshes = 0
        val apps = ManagedApps(record, fixture.session) { vpnRefreshes++ }
        assertNull(apps.refreshCatalogue())

        val apk = LocalApk(packageName, 7L, "1.7", "signature", "digest", 1L, "Example")
        val installed = MdmApps(listOf(MdmApp(apk.toMdmRow(), installedVersionCode = 7)))
        val daemon = FakeDaemon()
        fixture.attach(daemon, 1)
        daemon.completeHandshake()
        fixture.session.state.filterIsInstance<PrimaryDaemonSession.State.Ready>().first()

        coroutineScope {
            val stale = async(start = CoroutineStart.UNDISPATCHED) { runCatching { apps.refreshCatalogue() } }
            val staleReply = daemon.next(Methods.MdmApps)
            val replacement = fixture.attach(daemon, 2)
            daemon.completeHandshake()
            fixture.session.state.filterIsInstance<PrimaryDaemonSession.State.Ready>()
                .first { it.session === replacement }

            staleReply.success(Methods.MdmApps, installed)
            assertEquals(ErrorCode.DISCONNECTED, (stale.await().exceptionOrNull() as RpcException).code)
            assertEquals(saved, record.state)
            assertEquals(0, vpnRefreshes)

            val current = async(start = CoroutineStart.UNDISPATCHED) { apps.refreshCatalogue() }
            daemon.next(Methods.MdmApps).success(Methods.MdmApps, installed)
            assertEquals(installed, current.await())
            val settled = saved.copy(managedApps = listOf(packageName), installClaims = emptyList())
            assertEquals(settled, record.state)
            assertEquals(settled, AppStateCodec.decode(file.readText()))
            assertEquals(1, vpnRefreshes)
        }
    }

    @Test
    fun uninstallAndCatalogueDeletionSettleTheirOwnRecords() = withSession { fixture ->
        val store = AppStateStore(temp.root.resolve(AppStateStore.FILE_NAME))
        val uninstallPackage = "example.uninstall"
        val deletePackage = "example.delete"
        val remainingClaim = InstallClaim(deletePackage, 7, 2L)
        val saved = store.loadOrSeed(
            AppState(
                mdmScope = listOf(uninstallPackage, deletePackage),
                managedApps = listOf(uninstallPackage, deletePackage),
                installClaims = listOf(InstallClaim(uninstallPackage, 7, 1L), remainingClaim),
            ),
        ).state
        val record = fixture.startRecord(store)
        val apps = ManagedApps(record, fixture.session) {}
        val daemon = FakeDaemon()
        fixture.attach(daemon, 1)
        daemon.completeHandshake()
        fixture.session.state.filterIsInstance<PrimaryDaemonSession.State.Ready>().first()

        coroutineScope {
            val uninstall = async(start = CoroutineStart.UNDISPATCHED) { apps.uninstallOutside(uninstallPackage) }
            daemon.next(Methods.MdmUninstall).fail(ErrorCode.NOT_FOUND)
            uninstall.await()
            val uninstalled = saved.copy(managedApps = listOf(deletePackage), installClaims = listOf(remainingClaim))
            assertEquals(uninstalled, record.state)

            val delete = async(start = CoroutineStart.UNDISPATCHED) { apps.deleteOutsideRegistration(deletePackage) }
            daemon.next(Methods.MdmRowDelete).success(Methods.MdmRowDelete, Unit)
            delete.await()
            assertEquals(uninstalled.copy(mdmScope = listOf(uninstallPackage)), record.state)
        }
    }

    private fun withSession(test: suspend (Fixture) -> Unit) = runBlocking {
        withTimeout(5_000) {
            val fixture = Fixture(this)
            try {
                test(fixture)
            } finally {
                fixture.observer.cancel()
            }
        }
    }

    private class Fixture(val scope: CoroutineScope) {
        private val attachments = MutableStateFlow<Attachment?>(null)
        val ready = mutableListOf<Attachment>()
        var policy: DevicePolicy? = POLICY
        var onReady: (Attachment) -> Unit = {}
        val session = PrimaryDaemonSession(
            scope,
            { policy },
            {
                ready += it
                onReady(it)
            },
            attachments,
            { receive ->
                object : IDaemonCallback.Default() {
                    override fun onFrame(frame: String?) = receive(frame)
                }
            },
        )
        val observer = session.start()

        fun attach(daemon: FakeDaemon, generation: Long): Attachment =
            Attachment(daemon.service, generation).also { attachments.value = it }

        suspend fun startRecord(store: AppStateStore, onPublish: (AppState) -> Unit = {}): PrimaryState {
            var state = AppState()
            val record = PrimaryState(store, scope, { state }, { next, _ ->
                state = next
                onPublish(next)
            }) { error(it) }
            record.start { loaded -> check(loaded) }
            record.awaitLoad()
            return record
        }
    }

    private class FakeDaemon {
        val calls = Channel<Call>(Channel.UNLIMITED)
        private val binder = Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(IBinder::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "linkToDeath" -> null
                "unlinkToDeath" -> true
                else -> error(method.name)
            }
        } as IBinder
        val service = Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(IDaemonService::class.java),
        ) { _, method, args ->
            when (method.name) {
                "asBinder" -> binder
                "call" -> {
                    calls.trySend(Call(args[0] as String, args[1] as String, args[2] as IDaemonCallback))
                    null
                }
                else -> error(method.name)
            }
        } as IDaemonService

        suspend fun next(method: Method<*, *>): Call =
            calls.receive().also { assertEquals(method.name, it.name) }

        suspend fun answerIdentity() {
            next(Methods.SystemHello).success(Methods.SystemHello, hello())
            next(Methods.SystemStatus).success(
                Methods.SystemStatus,
                DaemonStatus(123, 1000, DaemonState.SERVING, BuildConfig.VERSION_CODE, 1010001, true, true, null),
            )
        }

        suspend fun completeHandshake() {
            answerIdentity()
            next(Methods.SystemPolicy).success(Methods.SystemPolicy, Unit)
            next(Methods.SystemPermissions).success(Methods.SystemPermissions, PermissionSnapshot(true, true, true, true))
        }
    }

    private class Call(val name: String, val params: String, private val callback: IDaemonCallback) {
        fun <R> success(method: Method<*, R>, value: R) {
            callback.onFrame(FrameCodec.encode(Frame.Response(1, encodeJson(method.result, value))))
        }

        fun fail(code: ErrorCode) {
            callback.onFrame(FrameCodec.encode(Frame.Failure(1, RpcError(code, code.name))))
        }
    }

    private companion object {
        val POLICY = DevicePolicy(false, false, false, false, emptyList())

        fun hello(version: Int = BuildConfig.VERSION_CODE) = HelloResult(version, 123, 1000, DaemonState.SERVING)
    }
}
