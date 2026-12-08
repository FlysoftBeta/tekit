package app.tekit.daemon.core

import android.os.DeadObjectException
import app.tekit.bridge.ISystemdCallback
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Frame
import app.tekit.protocol.FrameCodec
import app.tekit.protocol.RpcError
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AsyncRepliesTest {
    private class Recorder(private val dead: Boolean = false) {
        val frames = mutableListOf<String>()
        val delivered = CountDownLatch(1)

        val callback: ISystemdCallback = Proxy.newProxyInstance(
            ISystemdCallback::class.java.classLoader,
            arrayOf(ISystemdCallback::class.java),
        ) { _, method, args ->
            check(method.name == "onFrame")
            delivered.countDown()
            if (dead) throw DeadObjectException()
            frames += args[0] as String
            null
        } as ISystemdCallback
    }

    private fun scope() = CoroutineScope(SupervisorJob())

    @Test
    fun `the frame reaches the callback and the cleanup runs after it`() {
        val recorder = Recorder()
        val cleaned = CountDownLatch(1)
        val replies = AsyncReplies(scope())
        replies.reply(recorder.callback, onDone = { cleaned.countDown() }) { Frame.Response(0, JsonPrimitive("done")) }
        assertTrue(cleaned.await(5, TimeUnit.SECONDS))
        assertEquals(listOf(FrameCodec.encode(Frame.Response(0, JsonPrimitive("done")))), recorder.frames)
    }

    @Test
    fun `a dead callback still runs the cleanup once`() {
        val recorder = Recorder(dead = true)
        val cleanups = AtomicInteger()
        val cleaned = CountDownLatch(1)
        AsyncReplies(scope()).reply(recorder.callback, onDone = { cleanups.incrementAndGet(); cleaned.countDown() }) {
            Frame.Failure(0, RpcError(ErrorCode.IO_ERROR, "x"))
        }
        assertTrue(cleaned.await(5, TimeUnit.SECONDS))
        assertEquals(1, cleanups.get())
    }

    @Test
    fun `a missing callback releases the resources without running the call`() {
        val ran = AtomicInteger()
        val cleanups = AtomicInteger()
        AsyncReplies(scope()).reply(null, onDone = { cleanups.incrementAndGet() }) {
            ran.incrementAndGet()
            Frame.Response(0, JsonPrimitive(1))
        }
        assertEquals(0, ran.get())
        assertEquals(1, cleanups.get())
    }

    @Test
    fun `a cancelled scope still releases the resources`() {
        val job = Job()
        val scope = CoroutineScope(job)
        job.cancel()
        val cleaned = CountDownLatch(1)
        val gate = CompletableDeferred<Unit>()
        AsyncReplies(scope).reply(Recorder().callback, onDone = { cleaned.countDown() }) {
            gate.await()
            Frame.Response(0, JsonPrimitive(1))
        }
        assertTrue(cleaned.await(5, TimeUnit.SECONDS))
        scope.cancel()
    }
}
