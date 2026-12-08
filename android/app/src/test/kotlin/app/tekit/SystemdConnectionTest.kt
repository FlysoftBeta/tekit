package app.tekit

import app.tekit.bridge.ISystemdService
import java.lang.reflect.Proxy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Test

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
}
