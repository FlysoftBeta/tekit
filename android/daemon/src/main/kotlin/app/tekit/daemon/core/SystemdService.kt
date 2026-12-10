package app.tekit.daemon.core

import android.os.SystemClock
import app.tekit.daemon.common.DaemonEnv
import app.tekit.daemon.common.Framework
import app.tekit.daemon.core.device.ForegroundUsage
import app.tekit.daemon.core.mdm.IflyLogin
import app.tekit.daemon.core.mdm.OwnedApp
import app.tekit.protocol.Endpoints
import app.tekit.protocol.Handlers
import app.tekit.protocol.LogItemList
import app.tekit.protocol.Methods
import app.tekit.protocol.PingResult
import app.tekit.protocol.RecentTasks
import app.tekit.protocol.Role
import kotlin.time.Duration.Companion.minutes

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
        on(Methods.SystemdDeployComplete) { lease("confirming the deployment") { runtime.deploy.complete() } }
        on(Methods.SystemdDeployFail) { params -> lease("failing the deployment") { runtime.deploy.reject(params.detail) } }
        on(Methods.SystemdReboot) { lease("rebooting") { runtime.system.reboot() } }
        on(Methods.SystemdStartActivity) {
            lease("starting an activity") { runtime.system.startActivity(it.component) }
        }
        on(Methods.SystemdSetPolicy) {
            lease("applying the device policy") {
                runtime.logCollector.configure(it.logCollect)
                runtime.ensure.setPolicy(it)
            }
        }
        on(Methods.SystemdLogList) { runtime.logStore.list().let(::LogItemList) }
        on(Methods.SystemdLogDelete) { runtime.logStore.delete(it.id) }
        on(Methods.SystemdLogClear) { runtime.logCollector.clear() }
        on(Methods.SystemdLogTriggerNow) { runtime.logCollector.triggerNow() }
        on(Methods.SystemdMdmRemove) {
            lease("removing an MDM row") { runtime.ownedApps.forget(it.packageName) }
        }
        on(Methods.SystemdMdmReconcile) {
            lease("reconciling the MDM rows") { runtime.ownedApps.reconcile(it.scope.toSet(), it.managed.toSet()) }
        }
        on(Methods.SystemdUninstall) {
            lease("uninstalling ${it.packageName}") {
                Framework.uninstall(it.packageName, Endpoints.USER_ID)
                runtime.system.sendRefreshDataBroadcast()
            }
        }
        on(Methods.SystemdMdmInstall) {
            lease("installing ${it.app.packageName}") {
                runtime.ownedApps.assert(OwnedApp.of(it.app))
                runtime.installer.install(it.paths, it.app.packageName, it.app.versionCode, INSTALL_TIMEOUT)
            }
        }
        on(Methods.SystemdRecentTasks) { RecentTasks(SystemTasks.recent()) }
        on(Methods.SystemdTaskStart) { SystemTasks.start(it.taskId) }
        on(Methods.SystemdTaskRemove) { SystemTasks.remove(it.taskId) }
        on(Methods.SystemdForegroundSwitches) { ForegroundUsage.switches(runtime.system, it) }
        on(Methods.SystemdDisplayBaseline) { lease("measuring the display") { runtime.display.baseline(it.measure) } }
        on(Methods.SystemdDisplayTry) { lease("trying a display density") { runtime.display.attempt(it.density) } }
        on(Methods.SystemdDisplayConfirm) { lease("confirming the display density") { runtime.display.confirm() } }
        on(Methods.SystemdDisplayCancel) { lease("restoring the display density") { runtime.display.cancel() } }
        on(Methods.SystemdIflyLogin) { IflyLogin.read() }
        on(Methods.SystemdPermissions) { runtime.ensure.snapshot() }
        on(Methods.SystemdRepairPermissions) { lease("repairing permissions") { runtime.ensure.repair() } }
        on(Methods.SystemdTeardown) { runtime.teardown.run(it) }
        on(Methods.SystemdStop) { runtime.teardown.stopDaemon() }
        on(Methods.SystemdUpdateBegin) { lease("receiving a self-update") { runtime.updater.begin(it) } }
        on(Methods.SystemdUpdateCommit) { runtime.updater.commit() }
        on(Methods.SystemdUpdateStatus) { runtime.updater.requireStatus() }
    }

    /** Device-changing work: exclusive operations (update, teardown, stop) wait for it or refuse. */
    private suspend fun <T> lease(operation: String, block: suspend () -> T): T =
        runtime.lifecycle.lease(operation, block)

    private companion object {
        /** The App's normal install (OEM silent install + PackageManager poll). */
        val INSTALL_TIMEOUT = 5.minutes
    }
}
