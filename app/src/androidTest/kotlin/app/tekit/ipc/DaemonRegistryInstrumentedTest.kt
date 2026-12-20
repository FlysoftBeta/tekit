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
import android.os.Process
import android.os.UserManager
import androidx.test.platform.app.InstrumentationRegistry
import app.tekit.BuildConfig
import app.tekit.EngineerModeActivationService
import app.tekit.bridge.IDaemonService
import app.tekit.currentUserId
import app.tekit.ipc.testfixture.FirstRegistryBinderService
import app.tekit.ipc.testfixture.RegistryHandshakeFixture
import app.tekit.ipc.testfixture.SecondRegistryBinderService
import app.tekit.primary.PrimaryAdminReceiver
import app.tekit.primary.PrimaryDaemonSession
import app.tekit.primary.PrimaryDaemonSession.State
import app.tekit.protocol.DaemonState
import app.tekit.protocol.Endpoints
import app.tekit.protocol.Methods
import java.io.Closeable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Test

class DaemonRegistryInstrumentedTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext
    private var attachedFixture = false

    @Test
    fun remoteHandshakeRejectsMismatchedStatusAndRestoresSurvivorAfterDeath() = runBlocking {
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
                    assertEquals(
                        handshakeCalls + handshakeCalls + listOf(
                            Methods.SystemRepair.name, Methods.SystemStatus.name, Methods.SystemPermissions.name,
                        ),
                        session.requireReadyClient().call(RegistryHandshakeFixture.calls, Unit, WAIT_MS),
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

    private class FixtureBinding(private val app: Context, service: Class<out Service>) : ServiceConnection, Closeable {
        private val intent = Intent(app, service)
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
