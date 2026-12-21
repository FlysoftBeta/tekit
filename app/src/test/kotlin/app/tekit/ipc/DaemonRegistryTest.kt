package app.tekit.ipc

import android.os.IBinder
import app.tekit.bridge.IDaemonService
import java.lang.reflect.Proxy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DaemonRegistryTest {
    /** A daemon whose binder records its death recipients, like a remote process. */
    private class FakeDaemon(onLink: () -> Unit = {}) {
        private val recipients = mutableListOf<IBinder.DeathRecipient>()
        private val binder = Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(IBinder::class.java),
        ) { _, method, args ->
            when (method.name) {
                "linkToDeath" -> {
                    recipients += args[0] as IBinder.DeathRecipient
                    onLink()
                    null
                }
                "unlinkToDeath" -> recipients.remove(args[0])
                else -> throw UnsupportedOperationException(method.name)
            }
        } as IBinder
        val service = Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(IDaemonService::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "asBinder" -> binder
                "equals" -> proxy === args[0]
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "FakeDaemon"
                else -> throw UnsupportedOperationException(method.name)
            }
        } as IDaemonService
        val links: Int get() = recipients.size

        fun pendingDeathNotification(): () -> Unit {
            val notified = recipients.toList()
            return { notified.forEach { it.binderDied() } }
        }

        fun die() = pendingDeathNotification()()
    }

    @After
    fun clearRegistry() {
        DaemonRegistry.invalidateManagementAccess()
    }

    @Test
    fun theSurvivorOfAHandoffBecomesCurrentAgain() {
        val old = FakeDaemon()
        val new = FakeDaemon()
        DaemonRegistry.attach(new.service)
        val firstAttachment = requireNotNull(DaemonRegistry.attachment())
        DaemonRegistry.attach(old.service)

        old.die()
        assertSame(new.service, DaemonRegistry.daemon())
        assertTrue(requireNotNull(DaemonRegistry.attachment()).generation > firstAttachment.generation)

        new.die()
        assertNull(DaemonRegistry.daemon())
    }

    @Test
    fun aSupersededDaemonThatDiesDoesNotComeBack() {
        val old = FakeDaemon()
        val new = FakeDaemon()
        DaemonRegistry.attach(old.service)
        DaemonRegistry.attach(new.service)

        old.die()
        assertSame(new.service, DaemonRegistry.daemon())

        new.die()
        assertNull(DaemonRegistry.daemon())
    }

    @Test
    fun attachingTheSameDaemonAgainKeepsOneDeathLink() {
        val daemon = FakeDaemon()
        DaemonRegistry.attach(daemon.service)
        val firstAttachment = requireNotNull(DaemonRegistry.attachment())
        DaemonRegistry.attach(daemon.service)

        assertTrue(daemon.links == 1)
        assertTrue(requireNotNull(DaemonRegistry.attachment()).generation > firstAttachment.generation)
        daemon.die()
        assertNull(DaemonRegistry.daemon())
    }

    @Test
    fun losingManagementAccessWithdrawsEveryAttachmentWithoutNotifyingActivation() {
        val previous = FakeDaemon()
        val current = FakeDaemon()
        DaemonRegistry.attach(previous.service)
        DaemonRegistry.attach(current.service)
        val previousDeath = previous.pendingDeathNotification()
        val currentDeath = current.pendingDeathNotification()
        val changes = mutableListOf<IDaemonService?>()
        val listener = DaemonRegistry.Listener { changes += it }
        DaemonRegistry.addListener(listener)
        try {
            DaemonRegistry.invalidateManagementAccess()

            assertNull(DaemonRegistry.attachments.value)
            assertEquals(0, previous.links)
            assertEquals(0, current.links)
            currentDeath()
            assertNull(DaemonRegistry.daemon())
            assertEquals(listOf(current.service), changes)

            DaemonRegistry.attach(previous.service)
            previousDeath()
            assertSame(previous.service, DaemonRegistry.daemon())
            previous.die()
            assertNull(DaemonRegistry.daemon())
            assertEquals(listOf(current.service, previous.service, null), changes)
        } finally {
            DaemonRegistry.removeListener(listener)
        }
    }

    @Test
    fun anAttachThatOverlapsManagementAccessLossCannotPublish() {
        val epoch = DaemonRegistry.currentManagementAccessEpoch()
        val daemon = FakeDaemon(onLink = DaemonRegistry::invalidateManagementAccess)

        assertThrows(SecurityException::class.java) {
            DaemonRegistry.attach(daemon.service, epoch)
        }
        assertNull(DaemonRegistry.attachment())
        assertEquals(0, daemon.links)
    }

    @Test
    fun anAttachCallIsVisibleOnlyWhileItRuns() {
        assertFalse(DaemonRegistry.isAttaching())
        DaemonRegistry.attaching { assertTrue(DaemonRegistry.isAttaching()) }
        assertFalse(DaemonRegistry.isAttaching())
    }
}
