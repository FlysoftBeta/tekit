package app.tekit.daemon.eng

import android.net.LocalSocketAddress
import android.os.SystemClock
import android.util.Log
import app.tekit.daemon.common.DaemonEnv
import app.tekit.daemon.common.transport
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Events
import app.tekit.protocol.Frame
import app.tekit.protocol.FrameTransport
import app.tekit.protocol.Handlers
import app.tekit.protocol.Handshake
import app.tekit.protocol.Membership
import app.tekit.protocol.Modes
import app.tekit.protocol.NodeState
import app.tekit.protocol.Role
import app.tekit.protocol.RpcError
import app.tekit.protocol.RpcException
import app.tekit.protocol.RpcPeer
import app.tekit.protocol.closeQuietly
import app.tekit.protocol.decodePayload
import java.io.IOException
import java.security.SecureRandom
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class CmdSrvLink(
    private val scope: CoroutineScope,
    private val supervisor: Supervisor,
    private val handlers: Handlers,
    private val launcher: CmdSrvLauncher,
) {
    private sealed interface State {
        data object Offline : State
        data class Starting(val result: Deferred<RpcPeer>) : State
        data class Online(val peer: RpcPeer) : State
        data class Stopping(val peer: RpcPeer) : State
    }

    private val mutex = Mutex()
    private var state: State = State.Offline
    private val privEventsLock = Any()
    private val random = SecureRandom()
    private val address = LocalSocketAddress(Endpoints.CMDSRV_SOCKET_NAME, LocalSocketAddress.Namespace.ABSTRACT)

    suspend fun ensureOnline(): RpcPeer {
        requireSupportedMode()
        val result = mutex.withLock {
            when (val current = state) {
                is State.Online -> return current.peer
                is State.Starting -> current.result
                is State.Stopping -> throw RpcException(ErrorCode.UNAVAILABLE, "cmdsrv is stopping")
                State.Offline -> {
                    supervisor.cmdSrv(NodeState.STARTING)
                    scope.async(Dispatchers.IO) { startPeer() }.also { state = State.Starting(it) }
                }
            }
        }
        return result.await()
    }

    suspend fun peerIfOnline(): RpcPeer {
        requireSupportedMode()
        return mutex.withLock {
            (state as? State.Online)?.peer
                ?: throw RpcException(ErrorCode.UNAVAILABLE, "cmdsrv is not running")
        }
    }

    suspend fun stop() {
        requireSupportedMode()
        val peer = mutex.withLock {
            val online = state as? State.Online ?: return
            if (!online.peer.isOpen) return
            state = State.Stopping(online.peer)
            supervisor.cmdSrv(NodeState.STOPPING)
            online.peer
        }
        try {
            peer.shutdownAndClose()
        } finally {
            withContext(NonCancellable) { peerClosed(peer, peer.closed.await()) }
        }
    }

    private fun requireSupportedMode() {
        if (Modes.membership(supervisor.mode, Role.CMDSRV) == Membership.UNAVAILABLE) {
            throw RpcException(ErrorCode.UNSUPPORTED_MODE, "cmdsrv is unavailable in ${supervisor.mode} mode")
        }
    }

    private suspend fun startPeer(): RpcPeer {
        val (transport, ack) = try {
            val token = ByteArray(16).also(random::nextBytes).toHexString()
            launcher.launch(token)
            awaitHandshake(token)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            mutex.withLock {
                state = State.Offline
                supervisor.cmdSrv(NodeState.FAILED, detail = e.message)
            }
            throw e
        }

        return mutex.withLock {
            lateinit var peer: RpcPeer
            peer = RpcPeer("cmdsrv", transport, handlers, { event ->
                synchronized(privEventsLock) {
                    if (peer.isOpen) handleEvent(event)
                }
            }, scope)
            state = State.Online(peer)
            supervisor.cmdSrv(NodeState.ONLINE, ack.pid, ack.uid)
            peer.start()
            scope.launch { peerClosed(peer, peer.closed.await()) }
            peer
        }
    }

    private suspend fun awaitHandshake(token: String): Pair<FrameTransport, Frame.HelloAck> {
        val deadline = SystemClock.elapsedRealtime() + START_TIMEOUT_MS
        while (true) {
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) throw RpcException(ErrorCode.TIMEOUT, "start timed out")
            connectAndHandshake(token, deadline, remaining.toInt())?.let { return it }
            val retryDelay = minOf(RETRY_INTERVAL_MS, deadline - SystemClock.elapsedRealtime())
            if (retryDelay > 0) delay(retryDelay)
        }
    }

    private suspend fun connectAndHandshake(
        token: String,
        deadline: Long,
        connectTimeoutMs: Int,
    ): Pair<FrameTransport, Frame.HelloAck>? {
        val socket = connectSocket(address, connectTimeoutMs) ?: return null
        val transport = try {
            socket.transport()
        } catch (_: IOException) {
            closeQuietly(socket)
            return null
        }
        val remaining = deadline - SystemClock.elapsedRealtime()
        val ack = try {
            if (remaining <= 0) null else handshakeWithin(transport, token, remaining)
        } catch (_: RpcException) {
            null
        } catch (e: CancellationException) {
            closeQuietly(transport)
            throw e
        }
        if (ack != null && SystemClock.elapsedRealtime() < deadline) return transport to ack
        closeQuietly(transport)
        return null
    }

    private suspend fun handshakeWithin(transport: FrameTransport, token: String, remainingMs: Long): Frame.HelloAck =
        coroutineScope {
            // The startup deadline can expire sooner than Handshake's own deadline.
            val watchdog = launch {
                delay(remainingMs)
                closeQuietly(transport)
            }
            try {
                Handshake.initiate(transport, DaemonEnv.hello(Role.ENG, token), Role.CMDSRV)
            } finally {
                watchdog.cancel()
            }
        }

    private fun handleEvent(event: Frame.Event) {
        if (event.name == Events.PrivStateChanged.name) {
            supervisor.privChanged(Events.PrivStateChanged.decodePayload(event.payload))
        } else {
            Log.w(engLogTag, "Unknown cmdsrv event ${event.name}")
        }
    }

    private suspend fun peerClosed(peer: RpcPeer, reason: RpcError) = mutex.withLock {
        val next = when (val current = state) {
            State.Offline, is State.Starting -> return@withLock
            is State.Online -> {
                if (current.peer !== peer) return@withLock
                NodeState.FAILED
            }
            is State.Stopping -> {
                if (current.peer !== peer) return@withLock
                NodeState.OFFLINE
            }
        }
        // The write loop can close the peer while a priv event is still being handled.
        synchronized(privEventsLock) { supervisor.clearPrivs() }
        state = State.Offline
        supervisor.cmdSrv(next, detail = reason.message.takeIf { next == NodeState.FAILED })
    }

    private companion object {
        const val RETRY_INTERVAL_MS = 200L
        const val START_TIMEOUT_MS = 10_000L
    }
}
