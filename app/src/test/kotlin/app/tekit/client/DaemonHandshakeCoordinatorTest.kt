package app.tekit.client

import android.os.IBinder
import app.tekit.bridge.IDaemonService
import java.lang.reflect.Proxy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DaemonHandshakeCoordinatorTest {
    @Test
    fun delayedRequestsForTheOldPeerLeaveTheReplacementHandshakeRunning() = runBlocking {
        val old = daemon()
        val replacement = daemon()
        var current = old
        val scope = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext[Job]))
        val started = Channel<IDaemonService>(Channel.UNLIMITED)
        val cancelled = Channel<IDaemonService>(Channel.UNLIMITED)
        val disconnected = Channel<IDaemonService?>(Channel.UNLIMITED)
        val coordinator = DaemonHandshakeCoordinator(
            scope = scope,
            currentDaemon = { current },
            canHandshake = { true },
            onAttachment = {},
            onDisconnected = { disconnected.trySend(it) },
            handshake = { peer ->
                started.send(peer)
                try {
                    awaitCancellation()
                } finally {
                    cancelled.trySend(peer)
                }
            },
        )
        try {
            withTimeout(5_000) {
                coordinator.attachmentChanged(old)
                assertSame(old, started.receive())
                current = replacement
                coordinator.attachmentChanged(replacement)
                assertSame(replacement, started.receive())
                assertSame(old, cancelled.receive())

                coordinator.refresh(old)
                coordinator.attachmentChanged(old)
                coordinator.stopped(old)
                yield()
                assertTrue(started.tryReceive().isFailure)
                assertTrue(cancelled.tryReceive().isFailure)
                assertTrue(disconnected.tryReceive().isFailure)

                coordinator.stopped(replacement)
                assertSame(replacement, cancelled.receive())
                assertSame(replacement, disconnected.receive())
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun manualRetryLeavesAnActiveHandshakeAloneAndCanSkipTheRetryDelay() = runBlocking {
        val peer = daemon()
        val unrelated = daemon()
        val scope = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext[Job]))
        val started = Channel<Int>(Channel.UNLIMITED)
        val firstResult = CompletableDeferred<Boolean>()
        var starts = 0
        val coordinator = DaemonHandshakeCoordinator(
            scope = scope,
            currentDaemon = { peer },
            canHandshake = { true },
            onAttachment = {},
            onDisconnected = {},
            handshake = {
                starts++
                started.send(starts)
                starts == 1 && firstResult.await()
            },
            retryDelayMs = 60_000,
        )
        try {
            withTimeout(5_000) {
                coordinator.attachmentChanged(peer)
                assertTrue(started.receive() == 1)
                coordinator.refresh(peer, force = false)
                coordinator.stopped(unrelated)
                assertTrue(started.tryReceive().isFailure)

                firstResult.complete(true)
                yield()
                coordinator.refresh(peer, force = false)
                assertTrue(started.receive() == 2)
            }
        } finally {
            scope.cancel()
        }
    }

    private fun daemon(): IDaemonService {
        val binder = Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(IBinder::class.java),
        ) { _, method, _ -> throw UnsupportedOperationException(method.name) } as IBinder
        return Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(IDaemonService::class.java),
        ) { _, method, _ ->
            if (method.name == "asBinder") binder else throw UnsupportedOperationException(method.name)
        } as IDaemonService
    }
}
