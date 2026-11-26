package app.tekit.daemon.systemd

import app.tekit.daemon.common.DaemonEnv
import app.tekit.protocol.Endpoints
import app.tekit.protocol.Handlers
import app.tekit.protocol.Methods
import app.tekit.protocol.PingResult
import app.tekit.protocol.Role

/** Registers the App-facing RPC surface. */
internal class SystemdService(private val daemon: SystemdDaemon) {
    fun register(handlers: Handlers) = with(handlers) {
        on(Methods.Ping) {
            PingResult(Role.SYSTEMD, DaemonEnv.pid, DaemonEnv.uid, 0, DaemonEnv.processName)
        }
        on(Methods.SystemdStatus) { daemon.status() }
        on(Methods.SystemdBootstrapConfig) { daemon.bootstrap.configuration() }
        on(Methods.SystemdBootstrapStatus) { daemon.bootstrap.currentStatus() }
        on(Methods.SystemdBootstrapComplete) { daemon.bootstrap.complete() }
        on(Methods.SystemdDeviceInfo) { EngDeviceInfo.read() }
        on(Methods.SystemdReboot) {
            daemon.rootd.withClient { it.reboot() }
        }
        on(Methods.SystemdMdmUpsert) { daemon.mdm.upsert(it) }
        on(Methods.SystemdMdmRemove) { daemon.mdm.remove(it.packageName) }
        on(Methods.SystemdMdmPackages) { daemon.mdm.packages() }
        on(Methods.SystemdMdmApps) { daemon.mdm.rows() }
        on(Methods.SystemdAppListSync) { daemon.appList.sync(it.path) }
        on(Methods.SystemdPermissions) { daemon.permissions() }
        on(Methods.SystemdRepairPermissions) { daemon.repairPermissions() }
        on(Methods.SystemdUpdateBegin) { daemon.updater.begin(it) }
        on(Methods.SystemdUpdateWrite) { daemon.updater.write(it) }
        on(Methods.SystemdUpdateCommit) { daemon.updater.commit() }
        on(Methods.SystemdUpdateStatus) { daemon.updateStatus() }
    }
}
