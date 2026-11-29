package app.tekit.daemon.boot

import android.util.Log
import app.tekit.daemon.common.Framework
import app.tekit.daemon.common.InstalledPackage
import app.tekit.daemon.core.NetworkCheck
import app.tekit.daemon.core.Release
import app.tekit.daemon.core.SelfRecord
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
            val record = runtime.deploy.load()
            if (record == null) {
                Log.i(TAG, "no deployment record; running as the runtime daemon")
            } else {
                execute(record)
            }
        } catch (failure: RpcException) {
            fail(failure.message ?: failure.code.name)
        } catch (failure: Exception) {
            fail(failure.message ?: failure.javaClass.simpleName)
        }
        // The boot flow used its own bounded rootd attempts; now that this process keeps running as
        // the ordinary daemon, the background reconnect loop takes over.
        runtime.rootd.start()
    }

    private suspend fun execute(record: DeployRecord) {
        val deploy = record.deploy ?: run {
            Log.i(TAG, "the deployment input was already handed over; running as the runtime daemon")
            return
        }
        val manifest = Release.manifestOrThrow()
        val before = installedPackage()
        val installedVersion = before?.versionCode ?: -1
        // Only a run that already got this release's App installed resumes. A fresh installer run
        // starts at `starting` and redeploys everything, also when the same version is installed.
        val resumable = record.status.phase == DeployPhase.APP_INSTALLED ||
            record.status.phase == DeployPhase.COMPLETE
        if (resumable && installedVersion >= manifest.versionCode) {
            runtime.sdk.removePublishedApk()
            if (record.status.phase == DeployPhase.COMPLETE) {
                // A previous run finished everything except clearing the deployment input.
                runtime.deploy.complete()
                return
            }
            // The App is installed but the handover did not happen yet: re-run only the tail. The
            // network check and the database writes already succeeded in the previous run.
            runtime.system.startApp()
            awaitHandover()
            return
        }

        val self = SelfRecord.row(manifest)
        // rootd is the only way to run the MDM helpers; bring it up first.
        runtime.rootd.client()
        val network = NetworkCheck.check()
        Log.i(TAG, "the boot network answered as ${network.role} v${network.version}")
        runtime.deploy.writeStatus(DeployPhase.NETWORK_CHECKED)

        runtime.mdm.assertSelf(self)
        runtime.deploy.writeStatus(DeployPhase.MDM_WRITTEN)

        runtime.deploy.writeStatus(DeployPhase.INSTALLING)
        // The store row exists only while the install runs; the service row above is the whitelist.
        runtime.mdm.withSelfInStore(self) {
            runtime.sdk.silentInstall(Endpoints.CURRENT_APK)
            awaitInstalled(manifest.versionCode, before)
        }
        runtime.deploy.writeStatus(DeployPhase.APP_INSTALLED)

        try {
            runtime.permissions.repair()
        } catch (failure: RpcException) {
            Log.w(TAG, "could not repair the permissions before starting the App: ${failure.message}")
        }
        runtime.system.startApp()
        awaitHandover()
    }

    private fun installedPackage(): InstalledPackage? = try {
        Framework.installedPackage(Endpoints.APP_PACKAGE, Endpoints.USER_ID)
    } catch (failure: RpcException) {
        // NOT_FOUND is the normal "not installed" answer during a first deployment.
        null
    }

    /**
     * Waits for [versionCode] to be installed by this run. When the App was already installed
     * ([before]), its install time must also have moved, so a same-version redeploy waits for the
     * reinstall instead of passing at once.
     */
    private suspend fun awaitInstalled(versionCode: Int, before: InstalledPackage?) {
        val deadline = System.currentTimeMillis() + INSTALL_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            val installed = installedPackage()
            val reinstalled = before == null || installed?.lastUpdateTime != before.lastUpdateTime
            if (installed != null && installed.versionCode >= versionCode && reinstalled) {
                runtime.sdk.removePublishedApk()
                return
            }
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
            if (runtime.awaitDeployComplete(HANDOVER_POLL_TIMEOUT)) {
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
        const val INSTALL_TIMEOUT_MS = 10 * 60_000L
        const val INSTALL_POLL_MS = 1_000L
        val HANDOVER_POLL_TIMEOUT = 180.seconds
    }
}
