package app.tekit.daemon.boot

import android.util.Log
import app.tekit.daemon.common.Framework
import app.tekit.daemon.core.NetworkCheck
import app.tekit.daemon.core.Release
import app.tekit.daemon.core.SelfRecord
import app.tekit.daemon.core.SyncPlan
import app.tekit.daemon.core.SystemdRuntime
import app.tekit.daemon.core.UserUnlock
import app.tekit.protocol.DeployPhase
import app.tekit.protocol.DeployRecord
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The deployment decision machine of the boot entrypoint. It advances `state/deploy.json` from the
 * installer seed to the App handover; once the App confirmed the handover the process keeps running
 * as the ordinary runtime daemon.
 */
internal class Tekboot(
    private val scope: CoroutineScope,
    private val runtime: SystemdRuntime,
) {
    fun start() {
        scope.launch(Dispatchers.IO) { run() }
    }

    private suspend fun run() {
        try {
            UserUnlock.await(runtime.system)
            runtime.deploy.migrateLegacy()
            val record = runtime.deploy.load() ?: run {
                Log.i(TAG, "no deployment record; running as the runtime daemon")
                return
            }
            execute(record)
        } catch (failure: RpcException) {
            fail(failure.message ?: failure.code.name)
        } catch (failure: Exception) {
            fail(failure.message ?: failure.javaClass.simpleName)
        }
    }

    private suspend fun execute(record: DeployRecord) {
        val deploy = record.deploy ?: run {
            Log.i(TAG, "the deployment input was already handed over; running as the runtime daemon")
            return
        }
        val manifest = Release.manifestOrThrow()
        runtime.deploy.note("teksystemd boot started")
        val installedVersion = installedVersionCode()
        if (installedVersion >= manifest.versionCode) {
            if (record.status.phase == DeployPhase.COMPLETE) {
                // A previous run finished everything except clearing the deployment input.
                runtime.deploy.complete()
                return
            }
            // The App is installed but the handover did not happen yet: re-run only the tail. The
            // network check and the database writes already succeeded in the previous run.
            runtime.deploy.writeStatus(DeployPhase.APP_INSTALLED)
            runtime.system.startApp()
            awaitHandover()
            return
        }

        val self = SelfRecord.forBootstrap(manifest, deploy.appConfig.download)
        // rootd is the only way to run the MDM helpers; bring it up first and keep the deploy
        // record informative so the installer can see which step is slow.
        runtime.deploy.note("teksystemd boot started; starting tekrootd")
        runtime.rootd.client()
        runtime.deploy.note("tekrootd online; checking the boot network")
        val network = NetworkCheck.check(deploy.appConfig)
        Log.i(TAG, "the boot network answered as ${network.role} v${network.version}")
        runtime.deploy.writeStatus(DeployPhase.NETWORK_CHECKED, "boot network ${network.role} v${network.version}")

        runtime.deploy.note("writing the MDM databases")
        runtime.mdm.syncBoth(SyncPlan(ensureRow = self))
        runtime.mdm.hideSelf()
        runtime.deploy.writeStatus(DeployPhase.MDM_WRITTEN)

        runtime.system.sendRefreshDataBroadcast()
        runtime.deploy.writeStatus(DeployPhase.INSTALLING)
        runtime.sdk.silentInstall(Endpoints.CURRENT_APK)
        awaitInstalled(manifest.versionCode)
        runtime.deploy.writeStatus(DeployPhase.APP_INSTALLED)

        try {
            runtime.permissions.repair()
        } catch (failure: RpcException) {
            Log.w(TAG, "could not repair the permissions before starting the App: ${failure.message}")
        }
        runtime.deploy.note("starting the App and waiting for the handover")
        runtime.system.startApp()
        awaitHandover()
    }

    private fun installedVersionCode(): Int = try {
        Framework.versionCode(Endpoints.APP_PACKAGE, Endpoints.USER_ID)
    } catch (failure: RpcException) {
        // NOT_FOUND is the normal "not installed" answer during a first deployment.
        -1
    }

    private suspend fun awaitInstalled(versionCode: Int) {
        val deadline = System.currentTimeMillis() + INSTALL_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            val installed = try {
                Framework.versionCode(Endpoints.APP_PACKAGE, Endpoints.USER_ID)
            } catch (failure: RpcException) {
                -1
            }
            if (installed >= versionCode) return
            delay(INSTALL_POLL_MS)
        }
        throw RpcException(
            ErrorCode.TIMEOUT,
            "silentInstall did not install ${Endpoints.APP_PACKAGE} $versionCode within " +
                "${INSTALL_TIMEOUT_MS / 1000}s",
        )
    }

    /**
     * The handover is confirmed by the App through `systemd.deployComplete`. A timeout only means
     * the App is not there yet; the deployment record stays so the handover survives a daemon restart.
     */
    private suspend fun awaitHandover() {
        while (true) {
            if (runtime.awaitDeployComplete(HANDOVER_POLL_TIMEOUT.seconds)) {
                Log.i(TAG, "the App confirmed the deployment handover")
                return
            }
            Log.i(TAG, "the App has not confirmed the handover yet; keeping the deployment record")
        }
    }

    private suspend fun fail(detail: String) {
        Log.e(TAG, "deployment failed: $detail")
        try {
            runtime.deploy.fail(detail)
        } catch (failure: RpcException) {
            Log.e(TAG, "could not record the deployment failure: ${failure.message}", failure)
        }
        // Exit so the instance lock is released and a rerun of the installer can boot again.
        exitProcess(1)
    }

    private companion object {
        const val TAG = "teksystemd-boot"
        const val INSTALL_TIMEOUT_MS = 180_000L
        const val INSTALL_POLL_MS = 1_000L
        const val HANDOVER_POLL_TIMEOUT = 180_000L
    }
}
