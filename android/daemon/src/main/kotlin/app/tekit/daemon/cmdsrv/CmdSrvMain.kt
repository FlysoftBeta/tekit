package app.tekit.daemon.cmdsrv

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.SystemClock
import android.system.Os
import android.util.Log
import app.tekit.daemon.common.DaemonEnv
import app.tekit.daemon.common.closeSocket
import app.tekit.daemon.common.closeWithLog
import app.tekit.daemon.common.peerUid
import app.tekit.daemon.common.transport
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Events
import app.tekit.protocol.Frame
import app.tekit.protocol.FrameTransport
import app.tekit.protocol.Handlers
import app.tekit.protocol.Handshake
import app.tekit.protocol.Methods
import app.tekit.protocol.Modes
import app.tekit.protocol.Role
import app.tekit.protocol.RpcError
import app.tekit.protocol.RpcException
import app.tekit.protocol.RpcPeer
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import kotlin.system.exitProcess
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

object CmdSrvMain {
    private const val CONTROLLER_TIMEOUT_MS = 10_000L
    private val tag = DaemonEnv.tag(Role.CMDSRV)

    @JvmStatic
    fun main(args: Array<String>) {
        val deadline = SystemClock.elapsedRealtime() + CONTROLLER_TIMEOUT_MS
        if (Os.getuid() != Modes.ROOT_UID) {
            Log.e(tag, "cmdsrv must run as root")
            exitProcess(1)
        }
        if (args.size != 2 || args[0] != "--token" || args[1].isEmpty()) {
            Log.e(tag, "usage: CmdSrvMain --token <token>")
            exitProcess(1)
        }
        exitProcess(runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val server = try {
                    LocalServerSocket(Endpoints.CMDSRV_SOCKET_NAME)
                } catch (failure: IOException) {
                    Log.e(tag, "already running", failure)
                    return@runBlocking 1
                }
                try {
                    serve(server, args[1], deadline, scope)
                } finally {
                    closeWithLog("controller listener", tag, server::closeSocket)
                }
            } catch (failure: IOException) {
                Log.e(tag, "cmdsrv socket failed", failure)
                1
            } finally {
                scope.cancel()
            }
        })
    }

    private suspend fun serve(
        server: LocalServerSocket,
        token: String,
        deadline: Long,
        scope: CoroutineScope,
    ): Int {
        val transport = awaitController(server, token, deadline)
        if (transport == null) {
            Log.e(tag, "No controller connected within 10 seconds")
            return 1
        }

        val shutdown = CompletableDeferred<Unit>()
        lateinit var peer: RpcPeer
        val privs = PrivManager(scope) { event ->
            try {
                peer.emit(Events.PrivStateChanged, event)
            } catch (failure: RpcException) {
                Log.d(tag, "Could not emit ${event.state} for ${event.packageName}", failure)
            }
        }
        val handlers = Handlers().apply {
            on(Methods.Ping) { DaemonEnv.ping(Role.CMDSRV) }
            on(Methods.Shutdown) {
                shutdown.complete(Unit)
            }
            on(Methods.CmdSrvOpenPriv) { privs.open(it.packageName, it.uid) }
            on(Methods.CmdSrvClosePriv) { privs.close(it.packageName) }
            on(Methods.CmdSrvListPriv) { privs.list() }
            on(Methods.CmdSrvForward) { privs.forward(it.packageName, it.method, it.params) }
        }
        peer = RpcPeer("eng", transport, handlers, {}, scope)
        peer.start()
        val rejector = scope.launch(Dispatchers.IO) { rejectExtraConnections(server) }
        try {
            val reason = peer.closed.await()
            if (shutdown.isCompleted) {
                Log.i(tag, "Controller disconnected after requesting shutdown")
            } else {
                Log.i(tag, "Controller disconnected: ${reason.message}")
            }
            privs.closeAll()
        } finally {
            rejector.cancel()
        }
        return 0
    }

    private suspend fun awaitController(
        server: LocalServerSocket,
        token: String,
        deadline: Long,
    ): FrameTransport? = coroutineScope {
        val controller = CompletableDeferred<FrameTransport?>()
        val candidate = AtomicReference<LocalSocket?>()
        val timer = launch {
            delay((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0))
            if (controller.complete(null)) {
                closeWithLog("controller listener", tag, server::closeSocket)
                candidate.get()?.let { socket ->
                    closeWithLog("controller candidate", tag, socket::closeSocket)
                }
            }
        }
        try {
            withContext(Dispatchers.IO) {
                while (!controller.isCompleted) {
                    val socket = try {
                        server.accept()
                    } catch (failure: IOException) {
                        if (controller.isCompleted) break
                        throw failure
                    }
                    candidate.set(socket)
                    var handedOff = false
                    try {
                        if (controller.isCompleted) break
                        val transport = acceptEng(socket) { hello ->
                            if (socket.peerUid == Modes.ROOT_UID && hello.token == token) {
                                null
                            } else {
                                RpcError(ErrorCode.PERMISSION_DENIED, "invalid controller credentials")
                            }
                        }
                        handedOff = transport != null && controller.complete(transport)
                    } finally {
                        candidate.set(null)
                        if (!handedOff) closeWithLog("controller candidate", tag, socket::closeSocket)
                    }
                }
            }
            controller.await()
        } finally {
            timer.cancelAndJoin()
        }
    }

    private suspend fun rejectExtraConnections(server: LocalServerSocket) = coroutineScope {
        try {
            while (isActive) {
                val socket = server.accept()
                launch {
                    acceptEng(socket) {
                        RpcError(ErrorCode.UNAVAILABLE, "controller already connected")
                    }
                }.invokeOnCompletion {
                    closeWithLog("additional connection", tag, socket::closeSocket)
                }
            }
        } catch (failure: IOException) {
            if (isActive) Log.e(tag, "Could not accept an additional connection", failure)
        }
    }

    private suspend fun acceptEng(
        socket: LocalSocket,
        validate: (Frame.Hello) -> RpcError?,
    ): FrameTransport? = try {
        socket.transport().also {
            Handshake.accept(it, DaemonEnv.ack(Role.CMDSRV), Role.ENG, validate)
        }
    } catch (failure: RpcException) {
        Log.d(tag, "eng handshake failed", failure)
        null
    } catch (failure: IOException) {
        Log.d(tag, "eng connection failed", failure)
        null
    }
}
