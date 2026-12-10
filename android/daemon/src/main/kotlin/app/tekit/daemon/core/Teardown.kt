package app.tekit.daemon.core

import android.util.Log
import app.tekit.daemon.common.Framework
import app.tekit.daemon.core.deploy.Updater
import app.tekit.daemon.core.device.DisplayDensity
import app.tekit.daemon.core.ensure.EnsureEngine
import app.tekit.daemon.core.mdm.OwnedAppStore
import app.tekit.daemon.core.rootd.RootdLink
import app.tekit.daemon.core.rootd.RootdProtocol
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.TeardownFailure
import app.tekit.protocol.TeardownParams
import app.tekit.protocol.TeardownResult
import app.tekit.protocol.TeardownStep
import app.tekit.protocol.describe

/**
 * Removes tekit from the device on the App's request. Each [TeardownStep] is idempotent, so the App
 * can retry after a failure. The steps run in their declared order and a failed one does not stop
 * the next: the user asked to remove tekit, and every step that succeeds leaves less behind.
 *
 * [TeardownStep.DAEMON_DATA] and [TeardownStep.UNINSTALL_SELF] cannot be retried once done (the
 * daemon's own files and the App are gone), so they run only when every earlier step succeeded,
 * and only after the reply has been sent. teksystemd then exits.
 *
 * Both requests hold the instance exclusively: they wait briefly for running work and are refused
 * while a self-update or another exclusive operation holds the instance.
 */
internal class Teardown(
    private val system: SystemContext,
    private val ensure: EnsureEngine,
    private val ownedApps: OwnedAppStore,
    private val display: DisplayDensity,
    private val rootd: RootdLink,
    private val updater: Updater,
    private val lifecycle: SystemdLifecycle,
) {
    suspend fun run(params: TeardownParams): TeardownResult {
        val exclusive = lifecycle.exclusive("removing tekit", SystemdLifecycle.USER_DRAIN_MS)
        val steps = params.steps.toSet()
        val failures = mutableListOf<TeardownFailure>()
        try {
            updater.abandonUpload()
            ensure.stop()
            failures += runImmediate(steps, params)
        } catch (failure: Throwable) {
            ensure.start()
            exclusive.release()
            throw failure
        }
        val deferred = DEFERRED.filter { it in steps }
        if (failures.isEmpty() && deferred.isNotEmpty()) {
            exclusive.exitAfterReply { finish(deferred) }
        } else {
            // tekit stays installed, so it keeps its permissions until the App retries.
            ensure.start()
            exclusive.release()
        }
        return TeardownResult(failures)
    }

    private suspend fun runImmediate(steps: Set<TeardownStep>, params: TeardownParams): List<TeardownFailure> {
        val failures = mutableListOf<TeardownFailure>()
        for (step in IMMEDIATE.filter { it in steps }) {
            try {
                runStep(step, params)
                Log.i(TAG, "teardown step $step done")
            } catch (failure: RpcException) {
                Log.e(TAG, "teardown step $step failed: ${failure.describe()}", failure)
                failures += TeardownFailure(step, failure.toError())
            }
        }
        return failures
    }

    /**
     * Stops this daemon on the App's request: the reply goes out, tekrootd is shut down and
     * teksystemd exits through the exit hooks. tekrootd would exit by itself once it had no
     * controller for [RootdProtocol.NO_CONTROLLER_EXIT_MS]; stopping it here leaves no root process
     * behind a daemon that is gone.
     */
    suspend fun stopDaemon() {
        val exclusive = lifecycle.exclusive("stopping on the App's request", SystemdLifecycle.USER_DRAIN_MS)
        Log.i(TAG, "stopping on the App's request")
        exclusive.exitAfterReply { stopRootd(rootd::shutdown) }
    }

    private suspend fun runStep(step: TeardownStep, params: TeardownParams) {
        when (step) {
            TeardownStep.UNINSTALL_APPS -> params.managedApps.forEach { uninstall(it) }
            TeardownStep.MDM_DATABASES -> ownedApps.clear(params.mdmPackages)
            TeardownStep.MDM_POLICY -> {
                ensure.removeUsbPolicy()
                system.removeInstallWhitelisted(params.mdmPackages + Endpoints.APP_PACKAGE)
            }
            TeardownStep.SYSTEM -> restoreSystem()
            TeardownStep.DAEMON_DATA, TeardownStep.UNINSTALL_SELF ->
                throw RpcException(ErrorCode.INTERNAL, "$step runs after the reply")
        }
    }

    private suspend fun restoreSystem() {
        ensure.restore()
        display.reset()
    }

    /** Uninstalls [packageName]; one that is already gone counts as done. */
    private fun uninstall(packageName: String) {
        try {
            Framework.packageUid(packageName, Endpoints.USER_ID)
        } catch (failure: RpcException) {
            if (failure.code == ErrorCode.NOT_FOUND) return
            throw failure
        }
        Framework.uninstall(packageName, Endpoints.USER_ID)
    }

    /** Runs once the reply is on its way; nothing is left to report to, so failures are only logged. */
    private suspend fun finish(steps: List<TeardownStep>) {
        if (TeardownStep.DAEMON_DATA in steps) {
            try {
                rootd.withClient { client -> client.remove(Endpoints.TEKIT_DIR, recursive = true) }
                Log.i(TAG, "removed ${Endpoints.TEKIT_DIR}")
            } catch (failure: RpcException) {
                Log.e(TAG, "could not remove ${Endpoints.TEKIT_DIR}: ${failure.describe()}", failure)
            }
            stopRootd(rootd::shutdown)
        }
        if (TeardownStep.UNINSTALL_SELF in steps) {
            try {
                uninstall(Endpoints.APP_PACKAGE)
                Log.i(TAG, "uninstalled ${Endpoints.APP_PACKAGE}")
            } catch (failure: RpcException) {
                Log.e(TAG, "could not uninstall ${Endpoints.APP_PACKAGE}: ${failure.describe()}", failure)
            }
        }
        try {
            system.sendRefreshDataBroadcast()
        } catch (failure: RpcException) {
            Log.w(TAG, "could not refresh the MDM whitelist: ${failure.describe()}")
        }
        Log.i(TAG, "teardown finished")
    }

    companion object {
        private const val TAG = "teksystemd-teardown"

        /** Runs [shutdown]; a tekrootd that cannot be stopped is only logged, it exits on its own later. */
        internal suspend fun stopRootd(shutdown: suspend () -> Unit) {
            try {
                shutdown()
            } catch (failure: RpcException) {
                Log.e(TAG, "could not stop tekrootd: ${failure.describe()}", failure)
            }
        }

        private val DEFERRED = listOf(TeardownStep.DAEMON_DATA, TeardownStep.UNINSTALL_SELF)
        private val IMMEDIATE = TeardownStep.entries - DEFERRED.toSet()
    }
}
