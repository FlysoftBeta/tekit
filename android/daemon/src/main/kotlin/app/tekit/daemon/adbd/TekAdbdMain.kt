package app.tekit.daemon.adbd

import android.net.LocalServerSocket
import android.os.Looper
import android.util.Log
import app.tekit.activation.ActivationProgress
import app.tekit.activation.ActivationStep
import app.tekit.daemon.common.DaemonEnv
import app.tekit.daemon.core.deploy.DeployStore
import app.tekit.daemon.core.ProcessLock
import app.tekit.daemon.core.deploy.StateFiles
import app.tekit.daemon.core.SystemContext
import app.tekit.daemon.core.device.UserUnlock
import app.tekit.protocol.DeployPhase
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Role
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import java.io.File
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.system.exitProcess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

/**
 * The shell-uid (2000) bootstrap helper. The installer starts it from the pushed APK; it drives the
 * vendor engineering-mode UI through the system `UiAutomation` API and types the fixed
 * `teksystemd boot` command into the Adb Shell, then waits for tekboot to take over.
 *
 * It only writes the deployment status through the world-writable state directory; every Android
 * permission operation belongs to teksystemd.
 */
object TekAdbdMain {
    private var instanceLock: LocalServerSocket? = null

    @JvmStatic
    fun main(args: Array<String>) {
        val lock = ProcessLock.acquire(Endpoints.ADBD_LOCK_NAME)
        if (lock == null) {
            Log.e(TAG, "another tekadbd instance holds the ${Endpoints.ADBD_LOCK_NAME} lock")
            exitProcess(1)
        }
        instanceLock = lock
        DaemonEnv.setProcessName(Role.ADBD.processName)
        if (Looper.getMainLooper() == null) {
            @Suppress("DEPRECATION")
            Looper.prepareMainLooper()
        }
        val system = try {
            SystemContext.create()
        } catch (failure: RpcException) {
            Log.e(TAG, "cannot start without a system Context: ${failure.describe()}", failure)
            recordStartupFailure("could not create a system Context: ${failure.describe()}")
            exitProcess(1)
        }
        val exitCode = runBlocking(Dispatchers.IO) {
            try {
                run(system)
                0
            } catch (failure: RpcException) {
                Log.e(TAG, "bootstrap helper failed: ${failure.describe()}", failure)
                1
            } catch (failure: Exception) {
                Log.e(TAG, "bootstrap helper failed", failure)
                1
            }
        }
        exitProcess(exitCode)
    }

    private suspend fun run(system: SystemContext) {
        val store = DeployStore(StateFiles())
        // The seed becomes the record before anything else: from here on every write names its run.
        val adopted = try {
            store.adoptSeed() ?: store.read()
        } catch (failure: RpcException) {
            Log.e(TAG, "could not adopt the deployment seed: ${failure.describe()}", failure)
            throw failure
        }
        if (adopted == null) {
            Log.i(TAG, "there is no deployment waiting for tekadbd; nothing to launch")
            return
        }
        val deployId = adopted.deployId
        try {
            UserUnlock.await(system)
        } catch (failure: RpcException) {
            failSafely(store, "the device was not unlocked: ${failure.describe()}", deployId, OWNED_PHASES)
            throw failure
        }
        val record = try {
            store.advance(deployId, OWNED_PHASES, DeployPhase.LAUNCHING)
        } catch (failure: RpcException) {
            failSafely(store, "the deployment record is unreadable: ${failure.describe()}", deployId, from = null)
            throw failure
        }
        if (record == null) {
            Log.i(TAG, "deployment $deployId is not waiting for tekadbd; nothing to launch")
            return
        }
        val progress = try {
            startEngineerMode()
            driveAutomation()
        } catch (failure: RpcException) {
            failSafely(store, failure.describe(), deployId, LAUNCHING)
            throw failure
        }
        if (progress.step != ActivationStep.DONE) {
            failSafely(store, progress.message ?: "the engineering-mode automation failed", deployId, LAUNCHING)
            return
        }
        awaitTakeover(store, deployId)
    }

    /**
     * Polls the record until tekboot has claimed it ([DeployPhase.BOOTING] or later). The failure
     * on timeout is written only while the record is still [DeployPhase.LAUNCHING], so a tekboot
     * that claimed it meanwhile keeps the deployment.
     */
    private suspend fun awaitTakeover(store: DeployStore, deployId: String) {
        val deadline = System.currentTimeMillis() + TAKEOVER_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            val record = try {
                store.read()
            } catch (failure: RpcException) {
                Log.w(TAG, "could not read the deployment status: ${failure.describe()}")
                null
            }
            if (record != null && record.deployId != deployId) {
                Log.i(TAG, "deployment ${record.deployId} replaced $deployId; leaving it to its own run")
                return
            }
            if (record != null && record.status.phase != DeployPhase.LAUNCHING) {
                Log.i(TAG, "teksystemd took over the deployment (${record.status.phase})")
                return
            }
            delay(TAKEOVER_POLL_MS)
        }
        failSafely(
            store,
            "teksystemd did not take over the deployment within ${TAKEOVER_TIMEOUT_MS / 1000}s",
            deployId,
            LAUNCHING,
        )
    }

    /** The failure record is the only way the installer learns why bootstrap stopped. */
    private suspend fun failSafely(store: DeployStore, detail: String, deployId: String?, from: Set<DeployPhase>?) {
        try {
            store.fail(detail, deployId, from)
        } catch (failure: RpcException) {
            Log.e(TAG, "could not record the failure: ${failure.describe()}", failure)
        }
    }

    /** Records a failure that happened before the state machine could be entered. */
    private fun recordStartupFailure(detail: String) {
        try {
            runBlocking { DeployStore(StateFiles()).fail(detail, null, OWNED_PHASES) }
        } catch (failure: RpcException) {
            Log.e(TAG, "could not record the startup failure: ${failure.describe()}", failure)
        }
    }

    private fun startEngineerMode() {
        val component = "${Endpoints.ENGINEER_MODE_PACKAGE}/${Endpoints.ENGINEER_MODE_ACTIVITY}"
        val process = try {
            ProcessBuilder("/system/bin/am", "start", "-W", "-n", component)
                .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
                .redirectErrorStream(true)
                .start()
        } catch (failure: IOException) {
            throw RpcException(ErrorCode.INTERNAL, "could not run am start: ${failure.describe()}", failure)
        }
        val finished = try {
            process.waitFor(AM_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            process.destroyForcibly()
            throw RpcException(ErrorCode.INTERNAL, "interrupted while starting the engineering mode", failure)
        }
        if (!finished) {
            process.destroyForcibly()
            throw RpcException(ErrorCode.TIMEOUT, "am start -W did not finish within ${AM_TIMEOUT_MS / 1000}s")
        }
        val output = try {
            process.inputStream.bufferedReader().readText().trim()
        } catch (failure: IOException) {
            Log.w(TAG, "could not read the am start output", failure)
            ""
        }
        if (output.isNotEmpty()) Log.i(TAG, "am start -W: $output")
        if (process.exitValue() != 0) {
            throw RpcException(
                ErrorCode.INTERNAL,
                "could not start engineering mode ($component): ${output.ifBlank { "am exit ${process.exitValue()}" }}",
            )
        }
    }

    private fun driveAutomation(): ActivationProgress {
        // UiAutomation is thread-confined: connect and the polling loop stay on this one thread.
        val executor = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "tekadbd-automation") }
        try {
            val task = executor.submit(Callable { UiAutomationDriver().drive() })
            return task.get(AUTOMATION_DEADLINE_MS, TimeUnit.MILLISECONDS)
        } catch (failure: TimeoutException) {
            throw RpcException(ErrorCode.TIMEOUT, "the engineering-mode automation did not return in time", failure)
        } catch (failure: ExecutionException) {
            val cause = failure.cause
            if (cause is RpcException) throw cause
            throw RpcException(ErrorCode.INTERNAL, "the engineering-mode automation failed: ${cause?.message}", cause)
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            throw RpcException(ErrorCode.INTERNAL, "interrupted while driving the engineering mode", failure)
        } finally {
            executor.shutdownNow()
        }
    }

    private const val TAG = "tekadbd"
    private const val AM_TIMEOUT_MS = 10_000L
    private const val AUTOMATION_DEADLINE_MS = 75_000L
    private const val TAKEOVER_TIMEOUT_MS = 240_000L
    private const val TAKEOVER_POLL_MS = 500L

    /** The phases tekadbd may move the record from; tekboot owns every later one. */
    private val OWNED_PHASES = setOf(DeployPhase.STARTING, DeployPhase.LAUNCHING)
    private val LAUNCHING = setOf(DeployPhase.LAUNCHING)
}
