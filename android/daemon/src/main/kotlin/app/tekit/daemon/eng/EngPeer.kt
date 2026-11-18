package app.tekit.daemon.eng

import android.net.LocalSocket
import android.net.LocalSocketAddress
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.RpcPeer
import app.tekit.protocol.closeQuietly
import java.io.IOException

internal fun connectSocket(address: LocalSocketAddress, timeoutMs: Int? = null): LocalSocket? {
    val socket = LocalSocket()
    return try {
        if (timeoutMs != null) {
            // Creating the stream creates the fd. Android sets SO_SNDTIMEO as well as SO_RCVTIMEO.
            socket.inputStream
            socket.soTimeout = timeoutMs
        }
        socket.connect(address)
        if (timeoutMs != null) socket.soTimeout = 0
        socket
    } catch (_: IOException) {
        closeQuietly(socket)
        null
    }
}

internal suspend fun RpcPeer.shutdownAndClose() {
    try {
        call(Methods.Shutdown, Unit)
    } catch (e: RpcException) {
        if (e.code != ErrorCode.DISCONNECTED) throw e
    } finally {
        close()
    }
}
