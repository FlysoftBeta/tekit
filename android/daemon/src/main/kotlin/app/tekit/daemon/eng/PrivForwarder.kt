package app.tekit.daemon.eng

import app.tekit.protocol.ForwardParams
import app.tekit.protocol.Method
import app.tekit.protocol.Methods
import app.tekit.protocol.OpenPrivParams
import app.tekit.protocol.PrivInfo
import app.tekit.protocol.RpcPeer
import app.tekit.protocol.decodeResult
import app.tekit.protocol.encodeJson

/** Opens and calls cmdsrvprivs through cmdsrv. cmdsrv resolves the package UID itself. */
internal class PrivForwarder(private val cmdSrv: CmdSrvLink) {
    suspend fun open(packageName: String): PrivInfo =
        cmdSrv.ensureOnline().call(Methods.CmdSrvOpenPriv, OpenPrivParams(packageName))

    suspend fun <P, R> forward(packageName: String, method: Method<P, R>, params: P): R {
        val peer = cmdSrv.ensureOnline()
        peer.call(Methods.CmdSrvOpenPriv, OpenPrivParams(packageName))
        return peer.forward(packageName, method, params)
    }

    private suspend fun <P, R> RpcPeer.forward(packageName: String, method: Method<P, R>, params: P): R =
        method.decodeResult(call(Methods.CmdSrvForward, ForwardParams(
            packageName,
            method.name,
            encodeJson(method.params, params),
        )))
}
