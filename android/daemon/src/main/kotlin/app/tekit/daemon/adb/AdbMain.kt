package app.tekit.daemon.adb

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.system.ErrnoException
import android.system.Os
import android.util.Log
import app.tekit.daemon.common.DaemonEnv
import app.tekit.daemon.common.closeWithLog
import app.tekit.daemon.common.peerUid
import app.tekit.daemon.common.transport
import app.tekit.protocol.Endpoints
import app.tekit.protocol.FrameTransport
import app.tekit.protocol.Handlers
import app.tekit.protocol.Handshake
import app.tekit.protocol.Methods
import app.tekit.protocol.Modes
import app.tekit.protocol.Role
import app.tekit.protocol.RpcException
import app.tekit.protocol.RpcPeer
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Paths
import kotlin.system.exitProcess
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

object AdbMain {
    private val tag = DaemonEnv.tag(Role.ADB)

    @JvmStatic
    fun main(args: Array<String>) {
        if (Os.getuid() != Modes.SHELL_UID) {
            Log.e(tag, "adb must run as shell")
            exitProcess(1)
        }
        exitProcess(runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                withContext(Dispatchers.IO) { serve(scope) }
                0
            } catch (failure: IOException) {
                Log.e(tag, "adb socket failed", failure)
                1
            } catch (failure: ErrnoException) {
                Log.e(tag, "adb socket failed", failure)
                1
            } finally {
                scope.cancel()
            }
        })
    }

    private suspend fun serve(scope: CoroutineScope) {
        val path = Paths.get(Endpoints.ADB_SOCKET_PATH)
        val address = LocalSocketAddress(path.toString(), LocalSocketAddress.Namespace.FILESYSTEM)
        if (isListening(address)) {
            Log.i(tag, "already running")
            return
        }
        Files.deleteIfExists(path)
        val socket = LocalSocket()
        try {
            socket.bind(address)
        } catch (failure: IOException) {
            socket.use { throw failure }
        }
        try {
            socket.use {
                // The server wrapper borrows the descriptor from the bound LocalSocket.
                LocalServerSocket(socket.fileDescriptor).use { server ->
                    Os.chmod(path.toString(), 0b110_110_110)
                    while (true) {
                        if (serveEng(server.accept(), scope)) return
                    }
                }
            }
        } finally {
            Files.deleteIfExists(path)
        }
    }

    private fun isListening(address: LocalSocketAddress): Boolean = LocalSocket().use { socket ->
        try {
            socket.connect(address)
            true
        } catch (failure: IOException) {
            Log.d(tag, "No listener at ${address.name}", failure)
            false
        }
    }

    private suspend fun serveEng(socket: LocalSocket, scope: CoroutineScope): Boolean {
        val transport = acceptEng(socket) ?: return false
        val shutdown = CompletableDeferred<Unit>()
        val handlers = Handlers().apply {
            on(Methods.Ping) { DaemonEnv.ping(Role.ADB) }
            on(Methods.Shutdown) {
                shutdown.complete(Unit)
            }
            on(Methods.AdbResolveUid, AdbServices::resolveUid)
            on(Methods.AdbSetAlwaysOnVpn, AdbServices::setAlwaysOnVpn)
            on(Methods.AdbGetAlwaysOnVpn) { AdbServices.getAlwaysOnVpn() }
        }
        val peer = RpcPeer("eng", transport, handlers, {}, scope)
        peer.start()
        val reason = peer.closed.await()
        if (shutdown.isCompleted) {
            Log.i(tag, "eng disconnected after requesting shutdown")
            return true
        }
        Log.i(tag, "eng disconnected: ${reason.message}")
        return false
    }

    private suspend fun acceptEng(socket: LocalSocket): FrameTransport? {
        val transport = try {
            val uid = socket.peerUid
            if (uid != Modes.ROOT_UID && uid != Modes.SHELL_UID) {
                Log.w(tag, "Rejected connection from UID $uid")
                null
            } else {
                socket.transport().also {
                    Handshake.accept(it, DaemonEnv.ack(Role.ADB), Role.ENG) { null }
                }
            }
        } catch (failure: RpcException) {
            Log.d(tag, "eng handshake failed", failure)
            null
        } catch (failure: IOException) {
            Log.d(tag, "eng connection failed", failure)
            null
        }
        if (transport == null) {
            closeWithLog("eng socket", tag, socket::close)
        }
        return transport
    }
}
