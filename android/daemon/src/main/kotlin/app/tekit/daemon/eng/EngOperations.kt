package app.tekit.daemon.eng

import android.os.SystemClock
import app.tekit.daemon.common.DaemonEnv
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.ForwardParams
import app.tekit.protocol.Handlers
import app.tekit.protocol.Method
import app.tekit.protocol.Methods
import app.tekit.protocol.NodeIds
import app.tekit.protocol.NodeState
import app.tekit.protocol.NodeStatus
import app.tekit.protocol.OpenPrivParams
import app.tekit.protocol.PingReport
import app.tekit.protocol.PrivInfo
import app.tekit.protocol.ReadFileParams
import app.tekit.protocol.ResolveUidParams
import app.tekit.protocol.Role
import app.tekit.protocol.RpcError
import app.tekit.protocol.RpcException
import app.tekit.protocol.RpcPeer
import app.tekit.protocol.WriteFileParams
import app.tekit.protocol.decodeResult
import app.tekit.protocol.encodeJson
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

internal class EngOperations(
    private val supervisor: Supervisor,
    private val adb: AdbLink,
    private val cmdSrv: CmdSrvLink,
) {
    private val alwaysOnVpn = AlwaysOnVpnControl(supervisor.mode)

    private data class OpenedPriv(val peer: RpcPeer, val info: PrivInfo)

    fun register(handlers: Handlers) = with(handlers) {
        on(Methods.EngTopology) { supervisor.snapshot.value }
        on(Methods.EngPingAll) { pingAll() }
        on(Methods.EngResolveUid) { resolveUid(it.packageName) }
        on(Methods.EngSetAlwaysOnVpn, alwaysOnVpn::set)
        on(Methods.EngGetAlwaysOnVpn) { alwaysOnVpn.get() }
        on(Methods.EngStartCmdSrv) { cmdSrv.ensureOnline() }
        on(Methods.EngStopCmdSrv) { cmdSrv.stop() }
        on(Methods.EngStopAdb) { adb.stop() }
        on(Methods.EngOpenPriv) { openPriv(it.packageName).info }
        on(Methods.EngClosePriv) { cmdSrv.peerIfOnline().call(Methods.CmdSrvClosePriv, it) }
        on(Methods.EngPrivWhoami) { forwardToPriv(it.packageName, Methods.PrivWhoami, Unit) }
        on(Methods.EngWriteFile) {
            forwardToPriv(it.packageName, Methods.PrivWriteFile, WriteFileParams(it.path, it.content))
        }
        on(Methods.EngReadFile) {
            forwardToPriv(it.packageName, Methods.PrivReadFile, ReadFileParams(it.path))
        }
    }

    private suspend fun resolveUid(packageName: String) =
        adb.call(Methods.AdbResolveUid, ResolveUidParams(packageName, 0))

    private suspend fun openPriv(packageName: String): OpenedPriv {
        val uid = resolveUid(packageName).uid
        val peer = cmdSrv.ensureOnline()
        val info = peer.call(Methods.CmdSrvOpenPriv, OpenPrivParams(packageName, uid))
        return OpenedPriv(peer, info)
    }

    private suspend fun <P, R> forwardToPriv(packageName: String, method: Method<P, R>, params: P): R =
        openPriv(packageName).peer.forward(packageName, method, params)

    private suspend fun <P, R> RpcPeer.forward(packageName: String, method: Method<P, R>, params: P): R =
        method.decodeResult(call(Methods.CmdSrvForward, ForwardParams(
            packageName, method.name, encodeJson(method.params, params),
        )))

    private suspend fun pingAll(): List<PingReport> = coroutineScope {
        supervisor.snapshot.value.nodes.map { node -> async { ping(node) } }.awaitAll()
    }

    private suspend fun ping(node: NodeStatus): PingReport {
        if (node.state != NodeState.ONLINE) {
            return PingReport(node.id, null, null, RpcError(ErrorCode.UNAVAILABLE, "${node.id} is not online"))
        }
        val startedAt = SystemClock.elapsedRealtime()
        return try {
            val result = when (node.role) {
                Role.ENG -> return PingReport(node.id, DaemonEnv.ping(Role.ENG), 0, null)
                Role.ADB -> adb.call(Methods.Ping, Unit)
                Role.CMDSRV -> cmdSrv.peerIfOnline().call(Methods.Ping, Unit)
                Role.CMDSRV_PRIV -> cmdSrv.peerIfOnline().forward(
                    node.id.removePrefix(NodeIds.priv("")), Methods.Ping, Unit,
                )
            }
            PingReport(node.id, result, SystemClock.elapsedRealtime() - startedAt, null)
        } catch (e: RpcException) {
            PingReport(node.id, null, null, e.toError())
        }
    }
}
