package app.tekit.state

import android.os.IBinder
import app.tekit.bridge.ISystemdCallback
import app.tekit.bridge.ISystemdService
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import java.lang.reflect.Proxy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

private const val TIMEOUT_MS = 10_000L

class SystemdConnectionTest {
    private fun service(): ISystemdService = Proxy.newProxyInstance(
        ISystemdService::class.java.classLoader,
        arrayOf(ISystemdService::class.java),
    ) { proxy, method, args ->
        when (method.name) {
            "equals" -> proxy === args[0]
            "hashCode" -> System.identityHashCode(proxy)
            else -> error("not called")
        }
    } as ISystemdService

    private fun connected(instance: Long) = SystemdState(Connection.Connected(service(), instance), null)

    private val disconnected = SystemdState(Connection.Disconnected, null)

    @Test
    fun `a new instance without a visible disconnect is a new connection`() = runBlocking {
        val state = MutableStateFlow(disconnected)
        val seen = mutableListOf<Long?>()
        val job = launch { state.connectedInstances().collect { seen += it } }
        yield()
        state.value = connected(1)
        yield()
        // The attach handover: the disconnected snapshot is conflated away.
        state.value = disconnected
        state.value = connected(2)
        yield()
        job.cancel()
        assertEquals(listOf(null, 1L, 2L), seen)
    }

    @Test
    fun `status refreshes of the same instance emit nothing`() = runBlocking {
        val state = MutableStateFlow(connected(1))
        val seen = mutableListOf<Long?>()
        val job = launch { state.connectedInstances().collect { seen += it } }
        yield()
        state.value = connected(1).copy(status = null)
        state.value = connected(1)
        yield()
        job.cancel()
        assertEquals(listOf<Long?>(1L), seen)
    }

    @Test
    fun `a disconnect reports null`() = runBlocking {
        val state = MutableStateFlow(connected(3))
        val seen = mutableListOf<Long?>()
        val job = launch { state.connectedInstances().collect { seen += it } }
        yield()
        state.value = disconnected
        yield()
        job.cancel()
        assertEquals(listOf(3L, null), seen)
    }

    private fun fakeReplies() = PendingReplies {
        Proxy.newProxyInstance(
            ISystemdCallback::class.java.classLoader,
            arrayOf(ISystemdCallback::class.java),
        ) { _, _, _ -> null } as ISystemdCallback
    }

    private class FakeDaemon {
        val recipients = mutableListOf<IBinder.DeathRecipient>()
        val unlinked = mutableListOf<IBinder.DeathRecipient>()
        val called = CompletableDeferred<Unit>()

        private val binder = Proxy.newProxyInstance(
            IBinder::class.java.classLoader,
            arrayOf(IBinder::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "linkToDeath" -> recipients += args[0] as IBinder.DeathRecipient
                "unlinkToDeath" -> unlinked += args[0] as IBinder.DeathRecipient
                "equals" -> proxy === args[0]
                "hashCode" -> System.identityHashCode(proxy)
                else -> error("not called")
            }
            if (method.returnType == Boolean::class.javaPrimitiveType) true else null
        } as IBinder

        // Calls are accepted and never answered.
        val service = Proxy.newProxyInstance(
            ISystemdService::class.java.classLoader,
            arrayOf(ISystemdService::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "asBinder" -> binder
                "callAsync" -> {
                    // The status poller also sends calls; only the test's own method counts.
                    if (args[0] == Methods.Ping.name) called.complete(Unit)
                    null
                }
                "equals" -> proxy === args[0]
                "hashCode" -> System.identityHashCode(proxy)
                else -> error("not called")
            }
        } as ISystemdService
    }

    @Test
    fun `a replaced instance that dies fails its waiting calls and leaves the current one`() = runBlocking {
        withTimeout(TIMEOUT_MS) { replacedInstanceDies() }
    }

    private suspend fun replacedInstanceDies() = coroutineScope {
        val old = FakeDaemon()
        val new = FakeDaemon()
        SystemdConnection.attach(old.service, fakeReplies())
        val waiting = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { SystemdConnection.call(Methods.Ping, Unit) }
        }
        // call() hops to another thread; replace the instance only once its call is registered.
        withTimeout(TIMEOUT_MS) { old.called.await() }
        SystemdConnection.attach(new.service, fakeReplies())
        assertTrue(old.unlinked.isEmpty())

        old.recipients.single().binderDied()

        try {
            withTimeout(TIMEOUT_MS) { waiting.await() }.getOrThrow()
            fail("expected DISCONNECTED")
        } catch (error: RpcException) {
            assertEquals(ErrorCode.DISCONNECTED, error.code)
        }
        assertTrue(SystemdConnection.state.value.connected)
        new.recipients.single().binderDied()
        assertEquals(Connection.Disconnected, SystemdConnection.state.value.connection)
    }
}
