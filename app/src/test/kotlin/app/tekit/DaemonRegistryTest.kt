package app.tekit

import android.os.IBinder
import app.tekit.bridge.IDaemonService
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DaemonRegistryTest {
    /** A daemon whose binder records its death recipients, like a remote process. */
    private class FakeDaemon(private val dieWhenLinked: Boolean = false) {
        private val recipients = mutableListOf<IBinder.DeathRecipient>()
        private val binder = Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(IBinder::class.java),
        ) { _, method, args ->
            when (method.name) {
                "linkToDeath" -> {
                    val recipient = args[0] as IBinder.DeathRecipient
                    if (dieWhenLinked) recipient.binderDied() else recipients += recipient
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
        val deathRecipient: IBinder.DeathRecipient get() = recipients.single()

        fun die() = recipients.toList().forEach { it.binderDied() }
    }

    @Test
    fun theSurvivorOfAHandoffBecomesCurrentAgain() {
        val old = FakeDaemon()
        val new = FakeDaemon()
        DaemonRegistry.attach(new.service)
        DaemonRegistry.attach(old.service)

        old.die()
        assertSame(new.service, DaemonRegistry.daemon())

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
        val seen = mutableListOf<IDaemonService?>()
        val listener = DaemonRegistry.Listener { seen += it }
        DaemonRegistry.addListener(listener)
        try {
            DaemonRegistry.attach(daemon.service)
            val oldDeathRecipient = daemon.deathRecipient
            DaemonRegistry.attach(daemon.service)
            oldDeathRecipient.binderDied()
            assertEquals(1, daemon.links)
            assertSame(daemon.service, DaemonRegistry.daemon())
            assertEquals(listOf(null, daemon.service, daemon.service), seen)
        } finally {
            DaemonRegistry.removeListener(listener)
            daemon.die()
        }
    }

    @Test
    fun deathDuringAttachDoesNotReplaceTheCurrentDaemon() {
        val current = FakeDaemon()
        val dying = FakeDaemon(dieWhenLinked = true)
        DaemonRegistry.attach(current.service)
        val seen = mutableListOf<IDaemonService?>()
        val listener = DaemonRegistry.Listener { seen += it }
        DaemonRegistry.addListener(listener)
        try {
            val failure = assertThrows(RpcException::class.java) { DaemonRegistry.attach(dying.service) }
            assertEquals(ErrorCode.DISCONNECTED, failure.code)
            assertSame(current.service, DaemonRegistry.daemon())
            assertEquals(listOf(current.service), seen)
        } finally {
            DaemonRegistry.removeListener(listener)
            current.die()
        }
    }

    @Test
    fun concurrentAttachAndHandoffFallbackReachListenersInPublicationOrder() {
        val first = FakeDaemon()
        val replacement = FakeDaemon()
        val seen = mutableListOf<IDaemonService?>()
        val firstDelivery = CountDownLatch(1)
        val resumeDelivery = CountDownLatch(1)
        val blocked = AtomicBoolean()
        val executor = Executors.newSingleThreadExecutor()
        val listener = DaemonRegistry.Listener { daemon ->
            if (daemon === first.service && blocked.compareAndSet(false, true)) {
                firstDelivery.countDown()
                assertTrue(resumeDelivery.await(5, TimeUnit.SECONDS))
            }
            seen += daemon
        }
        DaemonRegistry.addListener(listener)
        try {
            val attach = executor.submit { DaemonRegistry.attach(first.service) }
            assertTrue(firstDelivery.await(5, TimeUnit.SECONDS))
            DaemonRegistry.attach(replacement.service)
            replacement.die()
            assertSame(first.service, DaemonRegistry.daemon())
            resumeDelivery.countDown()
            attach.get(5, TimeUnit.SECONDS)
            assertEquals(listOf(null, first.service, replacement.service, first.service), seen)
        } finally {
            resumeDelivery.countDown()
            executor.shutdown()
            executor.awaitTermination(5, TimeUnit.SECONDS)
            DaemonRegistry.removeListener(listener)
            first.die()
            replacement.die()
        }
    }

    @Test
    fun anAttachCallIsVisibleOnlyWhileItRuns() {
        assertFalse(DaemonRegistry.isAttaching())
        DaemonRegistry.attaching { assertTrue(DaemonRegistry.isAttaching()) }
        assertFalse(DaemonRegistry.isAttaching())
    }
}
