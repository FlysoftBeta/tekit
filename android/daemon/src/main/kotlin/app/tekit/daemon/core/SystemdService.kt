package app.tekit.daemon.core

import android.os.SystemClock
import app.tekit.daemon.common.DaemonEnv
import app.tekit.daemon.common.Framework
import app.tekit.protocol.Endpoints
import app.tekit.protocol.Handlers
import app.tekit.protocol.LauncherRemoveResult
import app.tekit.protocol.Methods
import app.tekit.protocol.PingResult
import app.tekit.protocol.RecentTasks
import app.tekit.protocol.Role

/** Registers the App-facing RPC surface. */
internal class SystemdService(private val runtime: SystemdRuntime) {
    fun register(handlers: Handlers) = with(handlers) {
        on(Methods.Ping) {
            PingResult(
                role = Role.SYSTEMD,
                pid = DaemonEnv.pid,
                uid = DaemonEnv.uid,
                uptimeMs = SystemClock.elapsedRealtime(),
                processName = DaemonEnv.processName,
            )
        }
        on(Methods.SystemdStatus) { runtime.status() }
        on(Methods.SystemdDeployConfig) { runtime.deploy.deployConfig() }
        on(Methods.SystemdDeployStatus) { runtime.deployStatus() }
        on(Methods.SystemdDeployComplete) { runtime.deploy.complete() }
        on(Methods.SystemdReboot) { runtime.system.reboot() }
        on(Methods.SystemdMdmUpsert) {
            runtime.mdm.upsert(it)
        }
        on(Methods.SystemdMdmRemove) {
            runtime.mdm.remove(it.packageName)
        }
        on(Methods.SystemdUninstall) {
            Framework.uninstall(it.packageName, Endpoints.USER_ID)
            runtime.system.sendRefreshDataBroadcast()
        }
        on(Methods.SystemdMdmInstall) {
            runtime.sdk.install(it.path, it.packageName, it.versionCode)
            runtime.system.sendRefreshDataBroadcast()
        }
        on(Methods.SystemdRecentTasks) { RecentTasks(SystemTasks.recent()) }
        on(Methods.SystemdTaskStart) { SystemTasks.start(it.taskId) }
        on(Methods.SystemdTaskRemove) { SystemTasks.remove(it.taskId) }
        on(Methods.SystemdAppListBegin) { runtime.appList.begin(it) }
        on(Methods.SystemdAppListChunk) { runtime.appList.chunk(it) }
        on(Methods.SystemdAppListPlan) { runtime.appList.plan() }
        on(Methods.SystemdAppListApply) { runtime.appList.apply(it) }
        on(Methods.SystemdIflyLogin) { IflyLogin.read() }
        on(Methods.SystemdLauncherEnsure) { runtime.launcher.ensure(it.userId, it.apps) }
        on(Methods.SystemdLauncherRemove) { LauncherRemoveResult(runtime.launcher.remove(it.packageName)) }
        on(Methods.SystemdPermissions) { runtime.snapshotPermissions() }
        on(Methods.SystemdRepairPermissions) { runtime.repairPermissions() }
        on(Methods.SystemdUpdateBegin) { runtime.updater.begin(it) }
        on(Methods.SystemdUpdateWrite) { runtime.updater.write(it) }
        on(Methods.SystemdUpdateCommit) { runtime.updater.commit() }
        on(Methods.SystemdUpdateStatus) { runtime.updater.currentStatus() }
    }
}
