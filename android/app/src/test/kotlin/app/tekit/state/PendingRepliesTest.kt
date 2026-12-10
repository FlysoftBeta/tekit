package app.tekit.state

import android.os.DeadObjectException
import app.tekit.bridge.ISystemdCallback
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import java.lang.reflect.Proxy
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PendingRepliesTest {
    private val sent = mutableListOf<(String) -> Unit>()

    private val replies = PendingReplies { onFrame ->
        sent += onFrame
        Proxy.newProxyInstance(
            ISystemdCallback::class.java.classLoader,
            arrayOf(ISystemdCallback::class.java),
        ) { _, _, _ -> null } as ISystemdCallback
    }

    private suspend fun expectDisconnected(block: suspend () -> Unit) {
        try {
            block()
            fail("expected DISCONNECTED")
        } catch (error: RpcException) {
            assertEquals(ErrorCode.DISCONNECTED, error.code)
        }
    }

    @Test
    fun `the delivered frame resumes its waiter`() = runBlocking {
        val result = async(start = CoroutineStart.UNDISPATCHED) { replies.await { } }
        yield()
        sent.single()("frame")
        assertEquals("frame", result.await())
    }

    @Test
    fun `waiters are matched to their own callbacks`() = runBlocking {
        val first = async(start = CoroutineStart.UNDISPATCHED) { replies.await { } }
        val second = async(start = CoroutineStart.UNDISPATCHED) { replies.await { } }
        sent[1]("second")
        sent[0]("first")
        assertEquals("first", first.await())
        assertEquals("second", second.await())
    }

    @Test
    fun `closing fails waiting calls as disconnected`() = runBlocking {
        val result = async(start = CoroutineStart.UNDISPATCHED) { runCatching { replies.await { } } }
        replies.close()
        expectDisconnected { result.await().getOrThrow() }
    }

    @Test
    fun `a call on a closed instance fails as disconnected`() = runBlocking {
        replies.close()
        expectDisconnected { replies.await { fail("nothing may be sent") } }
    }

    @Test
    fun `a dead binder while sending fails as disconnected`() = runBlocking {
        expectDisconnected { replies.await { throw DeadObjectException() } }
    }

    @Test
    fun `a cancelled caller stops waiting and a late frame is dropped`() = runBlocking {
        val result = async(start = CoroutineStart.UNDISPATCHED) { replies.await { } }
        result.cancelAndJoin()
        assertTrue(result.isCancelled)
        sent.single()("late")
        replies.close()
        assertFalse(result.isCompleted && !result.isCancelled)
    }

    @Test
    fun `a repeated frame is ignored`() = runBlocking {
        val result = async(start = CoroutineStart.UNDISPATCHED) { replies.await { } }
        sent.single()("one")
        sent.single()("two")
        assertEquals("one", result.await())
    }
}
