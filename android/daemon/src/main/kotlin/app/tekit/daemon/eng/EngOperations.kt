package app.tekit.daemon.eng

import android.os.SystemClock
import app.tekit.daemon.common.DaemonEnv
import app.tekit.daemon.common.Framework
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Handlers
import app.tekit.protocol.Methods
import app.tekit.protocol.NodeIds
import app.tekit.protocol.NodeState
import app.tekit.protocol.NodeStatus
import app.tekit.protocol.PingReport
import app.tekit.protocol.ReadFileParams
import app.tekit.protocol.ResolveUidResult
import app.tekit.protocol.Role
import app.tekit.protocol.RpcError
import app.tekit.protocol.RpcException
import app.tekit.protocol.WriteFileParams
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

internal class EngOperations(
    private val supervisor: Supervisor,
    private val adb: AdbLink,
    private val cmdSrv: CmdSrvLink,
    private val priv: PrivForwarder,
    private val mdm: MdmOperations,
    private val bootstrap: EngBootstrap,
) {
    private val alwaysOnVpn = AlwaysOnVpnControl()

    fun register(handlers: Handlers) = with(handlers) {
        on(Methods.EngTopology) { supervisor.snapshot.value }
        on(Methods.EngPingAll) { pingAll() }
        on(Methods.EngResolveUid) { resolveUid(it.packageName) }
        on(Methods.EngSetAlwaysOnVpn, alwaysOnVpn::set)
        on(Methods.EngGetAlwaysOnVpn) { alwaysOnVpn.get() }
        on(Methods.EngStartCmdSrv) { cmdSrv.ensureOnline() }
        on(Methods.EngStopCmdSrv) { cmdSrv.stop() }
        on(Methods.EngStopAdb) { adb.stop() }
        on(Methods.EngOpenPriv) { priv.open(it.packageName) }
        on(Methods.EngClosePriv) { cmdSrv.peerIfOnline().call(Methods.CmdSrvClosePriv, it) }
        on(Methods.EngPrivWhoami) { priv.forward(it.packageName, Methods.PrivWhoami, Unit) }
        on(Methods.EngWriteFile) {
            priv.forward(it.packageName, Methods.PrivWriteFile, WriteFileParams(it.path, it.content))
        }
        on(Methods.EngReadFile) {
            priv.forward(it.packageName, Methods.PrivReadFile, ReadFileParams(it.path))
        }

        on(Methods.EngDeviceInfo) { EngDeviceInfo.read() }
        on(Methods.EngBootstrapConfig) { bootstrap.configuration() }
        on(Methods.EngBootstrapStatus) { bootstrap.currentStatus() }
        on(Methods.EngBootstrapComplete) { bootstrap.complete() }
        on(Methods.EngMdmUpsert, mdm::upsert)
        on(Methods.EngMdmRemove) { mdm.remove(it.packageName) }
        on(Methods.EngMdmPackages) { mdm.packages() }
        on(Methods.EngReboot) { EngReboot.reboot() }
    }

    private fun resolveUid(packageName: String): ResolveUidResult = Framework.call("package manager query failed") {
        ResolveUidResult(packageName, Framework.packageUid(packageName, 0))
    }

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
                Role.CMDSRV_PRIV -> priv.forward(
                    node.id.removePrefix(NodeIds.priv("")), Methods.Ping, Unit,
                )
            }
            PingReport(node.id, result, SystemClock.elapsedRealtime() - startedAt, null)
        } catch (e: RpcException) {
            PingReport(node.id, null, null, e.toError())
        }
    }
}
