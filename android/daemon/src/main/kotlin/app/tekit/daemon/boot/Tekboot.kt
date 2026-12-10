package app.tekit.daemon.boot

import android.util.Log
import app.tekit.daemon.common.Framework
import app.tekit.daemon.common.InstalledPackage
import app.tekit.daemon.core.device.NetworkCheck
import app.tekit.daemon.core.mdm.OwnedApp
import app.tekit.daemon.core.deploy.Release
import app.tekit.daemon.core.SystemdLifecycle
import app.tekit.daemon.core.SystemdRuntime
import app.tekit.daemon.core.device.UserUnlock
import app.tekit.protocol.DeployPhase
import app.tekit.protocol.DeployRecord
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.ReleaseManifest
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * The deployment decision machine of the boot entrypoint. It takes `state/deploy.json` over from
 * tekadbd and advances it to the App handover, holding the instance exclusively until the App is
 * installed. The process then keeps running as the ordinary runtime daemon: the rootd keeper and
 * the updater start once the deployment has decided what the update state is.
 */
internal class Tekboot(
    private val scope: CoroutineScope,
    private val runtime: SystemdRuntime,
) {
    /**
     * The installer run this process deploys, known once it has read the record. Every write names
     * it, so a run that a newer installer run replaced stops writing. Only [run]'s coroutine
     * touches it.
     */
    private var deployId: String? = null

    /**
     * The phases the record may be in for this process to write it: tekadbd's until tekboot claims
     * the record, then only the phase this process wrote last. Only [run]'s coroutine touches it.
     */
    private var owned = setOf(DeployPhase.STARTING, DeployPhase.LAUNCHING)

    fun start() {
        scope.launch(Dispatchers.IO) { run() }
    }

    private suspend fun run() {
        val exclusive = try {
            runtime.lifecycle.exclusive("deploying tekit", SystemdLifecycle.USER_DRAIN_MS)
        } catch (failure: RpcException) {
            Log.w(TAG, "not deploying: ${failure.describe()}")
            return
        }
        val handover = try {
            UserUnlock.await(runtime.system)
            val record = runtime.deploy.read()
            if (record == null) {
                Log.i(TAG, "no deployment record; running as the runtime daemon")
                false
            } else {
                deployId = record.deployId
                execute(record, exclusive)
            }
        } catch (failure: Exception) {
            fail(failure, exclusive)
        }
        exclusive.release()
        runtime.updater.start()
        runtime.rootd.start()
        if (handover) awaitHandover()
    }

    /** Deploys as far as the App start; true when the App's handover confirmation is pending. */
    private suspend fun execute(record: DeployRecord, exclusive: SystemdLifecycle.Exclusive): Boolean {
        val input = record.deploy
        if (input == null) {
            Log.i(TAG, "the deployment input was already handed over; running as the runtime daemon")
            return false
        }
        if (Release.home == Endpoints.INCOMING_DIR) switchIn(input.release, exclusive)
        val manifest = Release.manifestOrThrow()
        val installedVersion = installedPackage()?.versionCode ?: -1
        when (record.status.phase) {
            DeployPhase.COMPLETE -> {
                // A previous run finished everything except clearing the deployment input.
                runtime.deploy.complete()
                return false
            }
            DeployPhase.APP_INSTALLED -> if (installedVersion >= manifest.versionCode) {
                // The App is installed but the handover did not happen yet: re-run only the tail.
                // The network check and the database writes already succeeded in the previous run.
                runtime.system.startApp()
                return true
            }
            DeployPhase.FAILED -> {
                // The installer reported the failure and stopped; only a new installer run deploys.
                Log.i(TAG, "the deployment failed earlier: ${record.status.detail}; running as the runtime daemon")
                return false
            }
            else -> Unit
        }
        // A fresh installer run starts at `starting` and redeploys everything, also when the same
        // version is installed.
        owned = CLAIMABLE
        advance(DeployPhase.BOOTING)

        // rootd is the only way to run the MDM helpers; bring it up first.
        runtime.rootd.client()
        requireRelease(input.release)
        runtime.updater.resetForDeployment()
        val network = NetworkCheck.check()
        Log.i(TAG, "the boot network answered as ${network.role} v${network.version}")
        advance(DeployPhase.NETWORK_CHECKED)

        runtime.ownedApps.assert(OwnedApp.Self)
        advance(DeployPhase.MDM_WRITTEN)

        advance(DeployPhase.INSTALLING)
        try {
            runtime.display.measure()
        } catch (failure: RpcException) {
            Log.w(TAG, "could not measure the display density: ${failure.describe()}", failure)
        }
        runtime.installer.install(listOf(Endpoints.CURRENT_APK), Endpoints.APP_PACKAGE, manifest.versionCode, INSTALL_TIMEOUT)
        advance(DeployPhase.APP_INSTALLED)

        try {
            runtime.ensure.repair()
        } catch (failure: RpcException) {
            Log.w(TAG, "could not repair the permissions before starting the App: ${failure.describe()}")
        }
        runtime.system.startApp()
        return true
    }

    /**
     * This process is the release the installer pushed over a running one into `incoming/`: it
     * claims the record, exchanges `incoming/` with `current/` and hands over to its own release's
     * boot entrypoint in `current/`, which deploys from the claimed record. The exchange is one
     * step, so `current/` is always a whole release, and happens here because this process holds
     * the instance: nothing else switches or starts from `current/` meanwhile. The release that was
     * running takes no part, so it never reads a record a newer release wrote.
     */
    private suspend fun switchIn(expected: ReleaseManifest?, exclusive: SystemdLifecycle.Exclusive): Nothing {
        owned = CLAIMABLE
        advance(DeployPhase.BOOTING)
        if (expected == null || Release.manifestAt(Endpoints.INCOMING_DIR) != expected) {
            throw RpcException(
                ErrorCode.NOT_FOUND,
                "${Endpoints.INCOMING_DIR} does not hold the release the installer pushed",
            )
        }
        // Started from this release's own tekrootd when the running one speaks another protocol.
        runtime.rootd.client()
        Log.i(TAG, "switching to the pushed release ${expected.versionCode}")
        try {
            runtime.rootd.withClient { it.exchange(Endpoints.INCOMING_DIR, Endpoints.CURRENT_DIR) }
        } catch (failure: RpcException) {
            // An outcome-unknown failure is settled by what `current/` holds once tekrootd answers again.
            if (!failure.code.mayHaveExecuted) throw failure
            runtime.rootd.client()
            if (Release.manifest() != expected) throw failure
        }
        val reason = exclusive.handOver { Release.launch(BOOT_ARGUMENT) }
        throw RpcException(ErrorCode.UNAVAILABLE, "the pushed release did not start from current/: $reason")
    }

    /**
     * The deployment runs from `current/`, which must hold the release the installer pushed;
     * `incoming/` then holds nothing or the release that was switched out.
     */
    private suspend fun requireRelease(expected: ReleaseManifest?) {
        if (expected != null && Release.manifest() != expected) {
            throw RpcException(
                ErrorCode.NOT_FOUND,
                "${Endpoints.CURRENT_DIR} does not hold the release ${expected.versionCode} the installer pushed",
            )
        }
        removeIncoming()
    }

    /** `incoming/` is empty or holds the release that was switched out; tekrootd removes it. */
    private suspend fun removeIncoming() {
        try {
            runtime.rootd.withClient { it.remove(Endpoints.INCOMING_DIR, recursive = true) }
        } catch (failure: RpcException) {
            if (failure.code != ErrorCode.NOT_FOUND) throw failure
        }
    }

    /**
     * Advances the record from the phase this process wrote last. A record of another run was
     * reseeded by a newer installer run, whose own tekboot takes over from this process.
     */
    private suspend fun advance(phase: DeployPhase) {
        val id = checkNotNull(deployId) { "the deployment record was not read" }
        runtime.deploy.advance(id, owned, phase) ?: throw RpcException(
            ErrorCode.UNAVAILABLE,
            "a new deployment replaced this one before $phase",
        )
        owned = setOf(phase)
    }

    private fun installedPackage(): InstalledPackage? = try {
        Framework.installedPackage(Endpoints.APP_PACKAGE, Endpoints.USER_ID)
    } catch (failure: RpcException) {
        // NOT_FOUND is the normal "not installed" answer during a first deployment.
        null
    }

    /**
     * The App confirms the handover through `systemd.deployComplete`, or rejects an input it cannot
     * adopt through `systemd.deployFail`. A timeout only means the App is not there yet; the
     * deployment record stays so the handover survives a daemon restart.
     */
    private suspend fun awaitHandover() {
        while (true) {
            if (runtime.awaitHandover(HANDOVER_POLL_TIMEOUT)) {
                Log.i(TAG, "the App settled the deployment handover: ${runtime.deploy.read()?.status?.phase}")
                return
            }
            Log.i(TAG, "the App has not confirmed the handover yet; keeping the deployment record")
        }
    }

    private suspend fun fail(failure: Exception, exclusive: SystemdLifecycle.Exclusive): Nothing {
        val detail = failure.describe()
        Log.e(TAG, "deployment failed: $detail", failure)
        try {
            runtime.deploy.fail(detail, deployId, owned)
        } catch (failure: RpcException) {
            Log.e(TAG, "could not record the deployment failure: ${failure.describe()}", failure)
        }
        // Exit so the instance lock is released and a rerun of the installer can boot again.
        exclusive.exitNow(1)
    }

    private companion object {
        const val TAG = "teksystemd-boot"
        const val BOOT_ARGUMENT = "boot"
        val INSTALL_TIMEOUT = 10.minutes
        val HANDOVER_POLL_TIMEOUT = 180.seconds

        /** The phases a fresh deployment claims the record from: tekadbd's and an earlier tekboot's. */
        val CLAIMABLE = setOf(
            DeployPhase.STARTING,
            DeployPhase.LAUNCHING,
            DeployPhase.BOOTING,
            DeployPhase.NETWORK_CHECKED,
            DeployPhase.MDM_WRITTEN,
            DeployPhase.INSTALLING,
            DeployPhase.APP_INSTALLED,
        )
    }
}
