package app.tekit.daemon.eng

import android.net.LocalSocketAddress
import app.tekit.daemon.common.DaemonEnv
import app.tekit.daemon.common.transport
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Handlers
import app.tekit.protocol.Handshake
import app.tekit.protocol.Method
import app.tekit.protocol.Role
import app.tekit.protocol.RpcException
import app.tekit.protocol.RpcPeer
import app.tekit.protocol.closeQuietly
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

internal class AdbLink(
    private val scope: CoroutineScope,
    private val supervisor: Supervisor,
    private val handlers: Handlers,
) {
    private val currentPeer = MutableStateFlow<RpcPeer?>(null)
    private val address = LocalSocketAddress(Endpoints.ADB_SOCKET_PATH, LocalSocketAddress.Namespace.FILESYSTEM)

    fun start() {
        scope.launch(Dispatchers.IO) {
            while (true) {
                val socket = connectSocket(address)
                if (socket == null) {
                    delay(DISCOVERY_INTERVAL_MS)
                    continue
                }
                val transport = try {
                    socket.transport()
                } catch (e: IOException) {
                    closeQuietly(socket)
                    supervisor.adbOffline(e.message)
                    delay(DISCOVERY_INTERVAL_MS)
                    continue
                }
                val ack = try {
                    Handshake.initiate(transport, DaemonEnv.hello(Role.ENG, null), Role.ADB)
                } catch (e: RpcException) {
                    closeQuietly(transport)
                    supervisor.adbOffline(e.message)
                    delay(DISCOVERY_INTERVAL_MS)
                    continue
                }
                val peer = RpcPeer("adb", transport, handlers, {}, scope)
                peer.start()
                currentPeer.value = peer
                supervisor.adbOnline(ack.pid, ack.uid)
                val reason = peer.closed.await()
                currentPeer.value = null
                supervisor.adbOffline(reason.message)
            }
        }
    }

    suspend fun <P, R> call(method: Method<P, R>, params: P): R = peer().call(method, params)

    suspend fun stop() = peer().shutdownAndClose()

    private fun peer(): RpcPeer = currentPeer.value
        ?: throw RpcException(ErrorCode.UNAVAILABLE, "adb is offline")

    private companion object {
        const val DISCOVERY_INTERVAL_MS = 1_000L
    }
}
