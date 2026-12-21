package app.tekit.ipc

import android.app.Service
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.UserManager
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import androidx.test.platform.app.InstrumentationRegistry
import app.tekit.BuildConfig
import app.tekit.EngineerModeActivationService
import app.tekit.bridge.IDaemonCallback
import app.tekit.bridge.IDaemonService
import app.tekit.currentUserId
import app.tekit.ipc.testfixture.FirstRegistryBinderService
import app.tekit.ipc.testfixture.RegistryHandshakeFixture
import app.tekit.ipc.testfixture.SecondRegistryBinderService
import app.tekit.primary.PrimaryAdminReceiver
import app.tekit.primary.PrimaryCompanionSetup
import app.tekit.primary.PrimaryDaemonSession
import app.tekit.primary.PrimaryDaemonSession.State
import app.tekit.primary.PrimaryState
import app.tekit.protocol.DaemonState
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Frame
import app.tekit.protocol.FrameCodec
import app.tekit.protocol.Methods
import app.tekit.sharing.PrimarySharingView
import app.tekit.state.AppConfig
import app.tekit.state.AppState
import app.tekit.state.AppStateCodec
import app.tekit.state.AppStateStore
import app.tekit.state.CompanionSetupIntent
import app.tekit.state.DockOpenMode
import app.tekit.ui.runCompanionSetupAndConnect
import java.io.Closeable
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

class DaemonRegistryInstrumentedTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext
    private var attachedFixture = false

    @Before
    fun requireUnmanagedMainUser() {
        assumeFalse(InstrumentationRegistry.getArguments().containsKey("managedProfileUser"))
        assumeTrue("The Binder fixture runs in Main User", currentUserId() == Endpoints.USER_ID)
        val users = checkNotNull(app.getSystemService(UserManager::class.java))
        assumeTrue("The Binder fixture requires a single user", users.userProfiles == listOf(Process.myUserHandle()))
        val policy = checkNotNull(app.getSystemService(DevicePolicyManager::class.java))
        assumeFalse(policy.isDeviceOwnerApp(app.packageName) || policy.isProfileOwnerApp(app.packageName))
        assumeFalse(policy.isAdminActive(ComponentName(app, PrimaryAdminReceiver::class.java)))
        assertNotEquals(Endpoints.SYSTEM_UID, Process.myUid())
        assertEquals(app.applicationInfo.uid, Process.myUid())
        assertFalse("The activation service must be inactive", EngineerModeActivationService.isConnected())
        assertFalse("The registry must start disconnected", DaemonRegistry.isConnected())
        assertFalse("The registry must start idle", DaemonRegistry.isAttaching())
    }

    @Test
    fun remoteDispatchRejectsInvalidRequestsAndClosesReceivedFiles() = runBlocking {
        FixtureBinding(app, FirstRegistryBinderService::class.java).use { fixture ->
            val daemon = fixture.connect()
            DaemonRegistry.attach(daemon)
            attachedFixture = true
            val unknown = "fixture.missing"
            val policy = Methods.SystemPolicy.name
            expectFailure(ErrorCode.BAD_REQUEST) { daemon.call(policy, "{", it) }
            expectFailure(ErrorCode.UNKNOWN_METHOD) { daemon.call(unknown, "{}", it) }
            expectFailure(ErrorCode.BAD_REQUEST) { daemon.callWithFiles(unknown, "{}", emptyArray(), it) }

            val (read, write) = ParcelFileDescriptor.createPipe()
            read.use {
                write.use {
                    expectFailure(ErrorCode.UNKNOWN_METHOD) { daemon.callWithFile(unknown, "{}", write, it) }
                    expectFailure(ErrorCode.UNKNOWN_METHOD) {
                        daemon.callWithFiles(unknown, "{}", arrayOf(write, write), it)
                    }
                    assertTrue("The caller owns the original descriptor", write.fileDescriptor.valid())
                }
                val reader = StructPollfd().apply {
                    fd = read.fileDescriptor
                    events = OsConstants.POLLIN.toShort()
                }
                assertEquals(1, Os.poll(arrayOf(reader), 1_000))
                assertTrue("Remote descriptors leaked", reader.revents.toInt() and OsConstants.POLLHUP != 0)
            }

            // A malformed exclusive call must leave the gate available for the next valid policy.
            val client = DaemonClient()
            client.call(Methods.SystemPolicy, RegistryHandshakeFixture.policy, WAIT_MS)
            assertEquals(
                listOf(policy, unknown, "callWithFiles($unknown)", "callWithFile($unknown)", "callWithFiles($unknown)", policy),
                client.call(RegistryHandshakeFixture.calls, Unit, WAIT_MS),
            )
        }
        awaitDisconnection()
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
            putString("tekitDaemonDispatch", "passed")
        })
    }

    private suspend fun expectFailure(expected: ErrorCode, send: (IDaemonCallback) -> Unit) {
        val reply = CompletableDeferred<String>()
        send(object : IDaemonCallback.Stub() {
            override fun onFrame(frame: String) {
                reply.complete(frame)
            }
        })
        val frame = FrameCodec.decode(withTimeout(WAIT_MS) { reply.await() })
        assertEquals(expected, (frame as Frame.Failure).error.code)
    }

    @Test
    fun remoteHandshakeRejectsMismatchedStatusAndRestoresSurvivorAfterDeath() = runBlocking {
        val readyAttachments = mutableListOf<DaemonRegistry.Attachment>()
        val session = PrimaryDaemonSession(this, { RegistryHandshakeFixture.policy }, { readyAttachments += it })
        val observer = session.start()
        try {
            FixtureBinding(app, FirstRegistryBinderService::class.java).use { first ->
                val survivor = first.connect()
                DaemonRegistry.attach(survivor)
                attachedFixture = true
                val original = checkNotNull(DaemonRegistry.attachment())
                assertSame(survivor, original.daemon)
                val initial = awaitReady(session, original)
                assertEquals(BuildConfig.PRODUCT_VERSION, initial.status.daemonVersion)
                assertEquals(DaemonState.SERVING, initial.status.state)
                assertEquals(Process.myUid(), initial.status.uid)
                assertEquals(Process.myUid(), initial.status.appUid)
                assertNotEquals(Process.myPid(), initial.status.pid)
                val originalClient = session.requireReadyClient()
                assertEquals(handshakeCalls, originalClient.call(RegistryHandshakeFixture.calls, Unit, WAIT_MS))

                FixtureBinding(app, SecondRegistryBinderService::class.java).use { second ->
                    val replacement = second.connect()
                    DaemonRegistry.attach(replacement)
                    val latest = checkNotNull(DaemonRegistry.attachment())
                    assertSame(replacement, latest.daemon)
                    assertTrue(latest.generation > original.generation)

                    val failed = awaitHandshake(session, latest) as? State.Failed
                    checkNotNull(failed) { "The mismatched fixture reached Ready" }
                    val mismatch = "daemon product version '${RegistryHandshakeFixture.mismatchedVersion}' " +
                        "does not match '${BuildConfig.PRODUCT_VERSION}'"
                    assertTrue(failed.error, failed.error.contains(mismatch))
                    assertFalse(session.client.isAvailable())
                    assertFalse(originalClient.isAvailable())
                    assertEquals(listOf(original), readyAttachments)
                    // Read the fixture trace over the registry attachment while Primary denies business calls.
                    assertEquals(
                        identityCalls,
                        DaemonClient().call(RegistryHandshakeFixture.calls, Unit, WAIT_MS),
                    )

                    second.close()
                    val restored = withTimeoutOrNull(WAIT_MS) {
                        DaemonRegistry.attachments.first { it?.daemon === survivor }
                    }
                    checkNotNull(restored) { "The registry did not restore the surviving Binder after replacement death" }
                    assertTrue(restored.generation > latest.generation)
                    assertFalse(replacement.asBinder().isBinderAlive)
                    assertEquals(initial.status, awaitReady(session, restored).status)
                    assertFalse(originalClient.isAvailable())
                    assertEquals(listOf(original, restored), readyAttachments)
                    assertEquals(
                        handshakeCalls + handshakeCalls,
                        session.requireReadyClient().call(RegistryHandshakeFixture.calls, Unit, WAIT_MS),
                    )
                    checkNotNull(session.repairPermissions()).join()
                    val repaired = session.current as State.Ready
                    assertSame(restored, repaired.session)
                    assertTrue(repaired.permissions.accessibility)
                    checkNotNull(session.refresh()).join()
                    assertEquals(initial.permissions, awaitReady(session, restored).permissions)
                    val refreshed = handshakeCalls + handshakeCalls + listOf(
                        Methods.SystemRepair.name, Methods.SystemStatus.name, Methods.SystemPermissions.name,
                    )
                    val client = session.requireReadyClient()
                    assertEquals(refreshed, client.call(RegistryHandshakeFixture.calls, Unit, WAIT_MS))

                    client.call(RegistryHandshakeFixture.detachPrimary, Unit, WAIT_MS)
                    withTimeout(WAIT_MS) { checkNotNull(session.refresh()).join() }
                    assertSame(restored, DaemonRegistry.attachment())
                    assertTrue(survivor.asBinder().isBinderAlive)
                    assertTrue(session.current is State.Failed)
                    assertFalse(client.isAvailable())
                    assertNull(session.readyDockTasks())
                    assertEquals(
                        refreshed + RegistryHandshakeFixture.detachPrimary.name + Methods.SystemStatus.name,
                        DaemonClient().call(RegistryHandshakeFixture.calls, Unit, WAIT_MS),
                    )
                }
            }
            awaitDisconnection()
            val disconnected = withTimeoutOrNull(WAIT_MS) { session.state.first { it === State.Disconnected } }
            assertSame("Primary did not disconnect after the surviving Binder died", State.Disconnected, disconnected)
            assertFalse(session.client.isAvailable())
        } finally {
            observer.cancelAndJoin()
        }

        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
            putString("tekitDaemonHandshake", "passed")
        })
    }

    @Test
    fun remoteCompanionSetupReplyPersistsSuccessOnlyAfterExplicitRetry() = runBlocking {
        val directory = Files.createTempDirectory(app.cacheDir.toPath(), "companion-setup-").toFile()
        val fixtureJob = Job(coroutineContext.job)
        val scope = CoroutineScope(coroutineContext + fixtureJob)
        try {
            val file = directory.resolve(AppStateStore.FILE_NAME)
            val store = AppStateStore(file)
            val pending = AppState(
                config = AppConfig(allowDocumentsUi = true, autoActivation = false),
                companionSetupIntent = CompanionSetupIntent.PENDING,
                vpnWanted = false,
                dockOpenMode = DockOpenMode.OVERLAY,
            )
            val confirmedPending = pending.copy(companionInstalled = true)
            store.loadOrSeed(pending)
            var published = AppState()
            val temp = directory.resolve("${file.name}.tmp")
            var blockResultWrite = false
            var stagedWriteFailure = false
            val record = PrimaryState(store, scope, { published }, { state, _ ->
                published = state
                if (blockResultWrite && state == confirmedPending && !stagedWriteFailure) {
                    // Block the first result write after retry saves PENDING. Store cleanup removes the directory.
                    check(temp.mkdir())
                    stagedWriteFailure = true
                }
            }) { error(it) }
            record.start {}
            assertNull(withTimeout(WAIT_MS) { record.awaitLoad() })

            fun assertRecord(expected: AppState) {
                assertEquals(expected, record.state)
                assertEquals(expected, AppStateCodec.decode(file.readText()))
            }

            lateinit var setup: PrimaryCompanionSetup
            val session = PrimaryDaemonSession(scope, { record.state.toDevicePolicy() }, { setup.onDaemonReady(it) })
            val setupError = CompletableDeferred<Pair<String, DaemonRegistry.Attachment?>>()
            setup = PrimaryCompanionSetup(scope, record, session, MutableStateFlow(null)) { message, attachment ->
                setupError.complete(message to attachment)
            }
            setup.observeConnection()
            session.start()
            FixtureBinding(
                app, FirstRegistryBinderService::class.java, RegistryHandshakeFixture.COMPANION_SETUP_ACTION,
            ).use { first ->
                val daemon = first.connect()
                DaemonRegistry.attach(daemon)
                attachedFixture = true
                val attachment = checkNotNull(DaemonRegistry.attachment())
                val initial = awaitReady(session, attachment)
                val (error, failedAttachment) = withTimeout(WAIT_MS) { setupError.await() }
                assertSame(attachment, failedAttachment)
                assertEquals(
                    "域外 Companion 设置未完成，2 项失败：UNAVAILABLE：fixture prerequisite unavailable；" +
                        "IO_ERROR：fixture write failed",
                    error,
                )
                withTimeout(WAIT_MS) { setup.operation.first { it == null } }
                assertRecord(pending)

                val automaticSetupCalls = handshakeCalls + Methods.CompanionSetup.name
                val client = session.requireReadyClient()
                assertEquals(automaticSetupCalls, client.call(RegistryHandshakeFixture.calls, Unit, WAIT_MS))

                // Await onReady as well so a replay cannot race the trace read.
                withTimeout(WAIT_MS) { checkNotNull(session.retry()).join() }
                assertEquals(initial.status, awaitReady(session, attachment).status)
                assertNull(setup.operation.value)
                val rehandshakeCalls = automaticSetupCalls + handshakeCalls
                assertEquals(rehandshakeCalls, client.call(RegistryHandshakeFixture.calls, Unit, WAIT_MS))
                assertRecord(pending)

                val handoffs = mutableListOf<PrimarySharingView>()
                var partialError: String? = null
                withTimeout(WAIT_MS) {
                    runCompanionSetupAndConnect(
                        retry = setup::retry,
                        showSetupResult = {
                            assertRecord(confirmedPending)
                            partialError = it
                        },
                        canConnect = { setup.canConnectAfterSetup },
                        readSharing = { error("Incomplete setup must not read the sharing grant") },
                        connect = { handoffs += it },
                    )
                }
                assertEquals("域外 Companion 设置未完成，1 项失败：IO_ERROR：fixture post-install write failed", partialError)
                assertTrue("Incomplete setup must leave the handoff idle", handoffs.isEmpty())
                // The confirmed record, ready Daemon and idle operation allow Settings to offer reinstall.
                assertTrue(session.hasLiveReadyAttachment())
                assertNull(setup.operation.value)
                assertFalse(setup.canConnectAfterAutomaticSetup(attachment.generation))
                val partialSetupCalls = rehandshakeCalls + Methods.CompanionSetup.name
                assertEquals(partialSetupCalls, client.call(RegistryHandshakeFixture.calls, Unit, WAIT_MS))

                val completed = confirmedPending.copy(companionSetupIntent = CompanionSetupIntent.DONE)
                blockResultWrite = true
                withTimeout(WAIT_MS) {
                    runCompanionSetupAndConnect(
                        retry = setup::retry,
                        showSetupResult = { assertNull(it) },
                        canConnect = { setup.canConnectAfterSetup },
                        readSharing = {
                            assertRecord(completed)
                            PrimarySharingView.Inactive
                        },
                        connect = { handoffs += it },
                    )
                }
                assertEquals(listOf(PrimarySharingView.Inactive), handoffs)
                assertTrue("The setup result must encounter a blocked temporary file", stagedWriteFailure)
                assertFalse("The recovered save must leave no temporary file", temp.exists())
                assertRecord(completed)
                assertEquals(
                    partialSetupCalls + Methods.CompanionSetup.name,
                    client.call(RegistryHandshakeFixture.calls, Unit, WAIT_MS),
                )
            }
            awaitDisconnection()
            assertFalse("The activation service must stay inactive", EngineerModeActivationService.isConnected())
        } finally {
            withContext(NonCancellable) {
                fixtureJob.cancelAndJoin()
                check(directory.deleteRecursively()) { "Unable to delete the temporary Companion setup record" }
            }
        }

        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
            putString("tekitCompanionSetupReply", "passed")
            putString("tekitCompanionPartialSetup", "passed")
        })
    }

    @After
    fun verifyFixtureCleanup() {
        if (attachedFixture) runBlocking { awaitDisconnection() }
    }

    private suspend fun awaitHandshake(
        session: PrimaryDaemonSession,
        attachment: DaemonRegistry.Attachment,
    ): State = checkNotNull(withTimeoutOrNull(WAIT_MS) {
        session.state.first { it.attachment === attachment && (it is State.Ready || it is State.Failed) }
    }) { "The handshake did not finish for generation ${attachment.generation}" }

    private suspend fun awaitReady(session: PrimaryDaemonSession, attachment: DaemonRegistry.Attachment): State.Ready {
        val result = awaitHandshake(session, attachment)
        if (result is State.Failed) error(result.error)
        val ready = result as State.Ready
        assertSame(attachment, session.readyAttachment())
        assertEquals(RegistryHandshakeFixture.permissions, ready.permissions)
        return ready
    }

    private suspend fun awaitDisconnection() {
        val disconnected = withTimeoutOrNull(WAIT_MS) {
            DaemonRegistry.attachments.first { it == null }
            true
        }
        assertEquals("The registry did not disconnect after closing the last fixture binding", true, disconnected)
    }

    private class FixtureBinding(
        private val app: Context,
        service: Class<out Service>,
        action: String? = null,
    ) : ServiceConnection, Closeable {
        private val intent = Intent(app, service).setAction(action)
        private val token = CompletableDeferred<IBinder>()
        private var bound = false

        suspend fun connect(): IDaemonService {
            val accepted = app.bindService(intent, this, Context.BIND_AUTO_CREATE)
            bound = true
            assertTrue("Unable to bind ${intent.component}", accepted)
            val binder = checkNotNull(withTimeoutOrNull(WAIT_MS) { token.await() }) {
                "Timed out binding ${intent.component}"
            }
            assertFalse("The fixture Binder must be remote", binder is Binder)
            return checkNotNull(IDaemonService.Stub.asInterface(binder))
        }

        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            token.complete(service)
        }

        override fun onServiceDisconnected(name: ComponentName) = Unit

        override fun onBindingDied(name: ComponentName) {
            token.completeExceptionally(IllegalStateException("Binding died for $name"))
        }

        override fun onNullBinding(name: ComponentName) {
            token.completeExceptionally(IllegalStateException("Missing Binder from $name"))
        }

        override fun close() {
            if (bound) {
                bound = false
                app.unbindService(this)
            }
        }
    }

    private companion object {
        const val WAIT_MS = 10_000L
        val identityCalls = listOf(Methods.SystemHello.name, Methods.SystemStatus.name)
        val handshakeCalls = identityCalls + listOf(Methods.SystemPolicy.name, Methods.SystemPermissions.name)
    }
}
