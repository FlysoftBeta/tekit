package app.tekit.daemon.core

import android.util.Log
import app.tekit.daemon.common.Framework
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.TeardownFailure
import app.tekit.protocol.TeardownParams
import app.tekit.protocol.TeardownResult
import app.tekit.protocol.TeardownStep
import app.tekit.protocol.UpdatePhase
import app.tekit.protocol.describe
import kotlin.system.exitProcess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Removes tekit from the device on the App's request. Each [TeardownStep] is idempotent, so the App
 * can retry after a failure. The steps run in their declared order and a failed one does not stop
 * the next: the user asked to remove tekit, and every step that succeeds leaves less behind.
 *
 * [TeardownStep.DAEMON_DATA] and [TeardownStep.UNINSTALL_SELF] cannot be retried once done (the
 * daemon's own files and the App are gone), so they run only when every earlier step succeeded,
 * and only after the reply has been sent. teksystemd then exits.
 */
internal class Teardown(
    private val scope: CoroutineScope,
    private val system: SystemContext,
    private val permissions: PermissionGuard,
    private val ownedApps: OwnedAppStore,
    private val display: DisplayDensity,
    private val rootd: RootdLink,
    private val updater: Updater,
) {
    private val mutex = Mutex()

    suspend fun run(params: TeardownParams): TeardownResult = mutex.withLock {
        if (updater.currentStatus().phase in UPDATE_RUNNING) {
            throw RpcException(ErrorCode.BAD_REQUEST, "a self-update is in progress")
        }
        val steps = params.steps.toSet()
        permissions.stop()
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
        val deferred = DEFERRED.filter { it in steps }
        if (failures.isEmpty() && deferred.isNotEmpty()) {
            scope.launch(Dispatchers.IO) { finish(deferred) }
        } else {
            // tekit stays installed, so it keeps its permissions until the App retries.
            permissions.start()
        }
        TeardownResult(failures)
    }

    /**
     * Stops this daemon on the App's request: the guard stops, the reply goes out and teksystemd
     * exits. tekrootd keeps running, so the next activation reconnects to it instead of launching it
     * through the engineering mode again.
     */
    suspend fun stopDaemon(): Unit = mutex.withLock {
        if (updater.currentStatus().phase in UPDATE_RUNNING) {
            throw RpcException(ErrorCode.BAD_REQUEST, "a self-update is in progress")
        }
        permissions.stop()
        scope.launch(Dispatchers.IO) {
            delay(REPLY_GRACE_MS)
            Log.i(TAG, "stopped on the App's request; exiting")
            exitProcess(0)
        }
    }

    private suspend fun runStep(step: TeardownStep, params: TeardownParams) {
        when (step) {
            TeardownStep.UNINSTALL_APPS -> params.managedApps.forEach { uninstall(it) }
            TeardownStep.MDM_DATABASES -> ownedApps.clear(params.mdmPackages)
            TeardownStep.MDM_POLICY -> {
                UsbDebugging.removePolicy()
                system.removeInstallWhitelisted(params.mdmPackages + Endpoints.APP_PACKAGE)
            }
            TeardownStep.SYSTEM -> restoreSystem()
            TeardownStep.DAEMON_DATA, TeardownStep.UNINSTALL_SELF ->
                throw RpcException(ErrorCode.INTERNAL, "$step runs after the reply")
        }
    }

    private suspend fun restoreSystem() {
        permissions.restore()
        if (system.secureString(SETTING_ASSISTANT) == Endpoints.ASSISTANT_COMPONENT) {
            system.clearSecureString(SETTING_ASSISTANT)
        }
        display.reset()
        UsbDebugging.setAdb(false)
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
        delay(REPLY_GRACE_MS)
        if (TeardownStep.DAEMON_DATA in steps) {
            try {
                rootd.withClient { client -> client.remove(Endpoints.TEKIT_DIR, recursive = true) }
                Log.i(TAG, "removed ${Endpoints.TEKIT_DIR}")
            } catch (failure: RpcException) {
                Log.e(TAG, "could not remove ${Endpoints.TEKIT_DIR}: ${failure.describe()}", failure)
            }
            try {
                rootd.shutdown()
            } catch (failure: RpcException) {
                Log.e(TAG, "could not stop tekrootd: ${failure.describe()}", failure)
            }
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
        Log.i(TAG, "teardown finished; exiting")
        exitProcess(0)
    }

    private companion object {
        const val TAG = "teksystemd-teardown"
        const val SETTING_ASSISTANT = "assistant"

        /** Lets the binder reply reach the App before its package and this daemon go away. */
        const val REPLY_GRACE_MS = 1_000L

        val DEFERRED = listOf(TeardownStep.DAEMON_DATA, TeardownStep.UNINSTALL_SELF)
        val IMMEDIATE = TeardownStep.entries - DEFERRED.toSet()

        val UPDATE_RUNNING = setOf(
            UpdatePhase.PREPARING,
            UpdatePhase.SWITCHING,
            UpdatePhase.RESTARTING,
            UpdatePhase.INSTALLING_APP,
            UpdatePhase.ROLLING_BACK,
        )
    }
}
