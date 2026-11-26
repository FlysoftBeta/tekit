package app.tekit.daemon.systemd

import android.util.Log
import app.tekit.daemon.common.Framework
import app.tekit.protocol.BootstrapConfig
import app.tekit.protocol.BootstrapPhase
import app.tekit.protocol.BootstrapStatus
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmApp
import app.tekit.protocol.RpcException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The bootstrap state machine. Runs on every daemon start while a bootstrap configuration exists
 * and the deployment is not complete yet, so an installer re-run resumes where it stopped.
 */
internal class Tekboot(
    private val scope: CoroutineScope,
    private val store: BootstrapStore,
    private val rootd: RootdLink,
    private val mdm: MdmOperations,
    private val system: SystemContext,
    private val sdk: MdmSdkClient,
) {
    private val mutex = Mutex()

    @Volatile
    private var started = false

    fun start() {
        if (started) return
        started = true
        scope.launch(Dispatchers.IO) {
            try {
                execute()
            } catch (failure: RpcException) {
                Log.e(TAG, "bootstrap failed", failure)
                fail(failure.message ?: failure.code.name)
            } catch (failure: Exception) {
                Log.e(TAG, "bootstrap failed", failure)
                fail(failure.message ?: failure.javaClass.simpleName)
            }
        }
    }

    /** Called by the App once it is attached; finishes the installer's wait. */
    suspend fun complete(): BootstrapStatus {
        val config = store.readConfig()
            ?: throw RpcException(ErrorCode.NOT_FOUND, "this device was not bootstrapped")
        val status = store.status.value
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "bootstrap has not started")
        if (status.phase == BootstrapPhase.COMPLETE) return status
        if (status.phase != BootstrapPhase.APP_INSTALLED) {
            throw RpcException(ErrorCode.BAD_REQUEST, "bootstrap is in ${status.phase} and cannot complete yet")
        }
        if (!Framework.installed(config.selfApp.packageName, Endpoints.USER_ID)) {
            throw RpcException(ErrorCode.NOT_FOUND, "${config.selfApp.packageName} is not installed")
        }
        val completed = BootstrapStatus(BootstrapPhase.COMPLETE, null, System.currentTimeMillis())
        store.writeStatus(completed)
        cleanup()
        rootd.withClient { it.startApp("${Endpoints.APP_PACKAGE}/${Endpoints.APP_PACKAGE}.MainActivity") }
        return completed
    }

    fun configuration(): BootstrapConfig =
        store.readConfig() ?: throw RpcException(ErrorCode.NOT_FOUND, "this device was not bootstrapped")

    fun currentStatus(): BootstrapStatus =
        store.status.value ?: throw RpcException(ErrorCode.NOT_FOUND, "bootstrap has not started")

    private suspend fun execute() {
        val config = store.readConfig() ?: run {
            Log.i(TAG, "no bootstrap configuration; running as a normal daemon")
            return
        }
        mutex.withLock {
            val installed = Framework.installed(config.selfApp.packageName, Endpoints.USER_ID)
            if (installed && store.readStatus()?.phase == BootstrapPhase.COMPLETE) {
                Log.i(TAG, "bootstrap already complete")
                if (store.status.value == null) {
                    store.writeStatus(BootstrapStatus(BootstrapPhase.COMPLETE, null, System.currentTimeMillis()))
                }
                return@withLock
            }
            if (installed) {
                // The App is already installed (for example a re-run after a crash): only re-write
                // the records and let the App confirm the handover.
                write(BootstrapPhase.APP_INSTALLED, null)
                return@withLock
            }
            run(config)
        }
    }

    private suspend fun run(config: BootstrapConfig) {
        write(BootstrapPhase.STARTING, null)
        rootd.client()
        val network = NetworkCheck.check(config)
        Log.i(TAG, "boot network answered as ${network.role} v${network.version}")
        write(BootstrapPhase.NETWORK_CHECKED, null)

        val self = config.selfApp
        mdm.writeSelfRow(mdm.selfRow(self))
        mdm.hideSelf()
        write(BootstrapPhase.MDM_WRITTEN, null)

        system.sendRefreshDataBroadcast()
        write(BootstrapPhase.INSTALLING, null)
        sdk.silentInstall(Endpoints.CURRENT_APK)
        awaitInstalled(self)
        write(BootstrapPhase.APP_INSTALLED, null)
    }

    private suspend fun awaitInstalled(app: MdmApp) {
        val deadline = System.currentTimeMillis() + INSTALL_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            if (Framework.installed(app.packageName, Endpoints.USER_ID)) return
            delay(INSTALL_POLL_MS)
        }
        throw RpcException(
            ErrorCode.TIMEOUT,
            "silentInstall did not install ${app.packageName} within ${INSTALL_TIMEOUT_MS / 1000}s",
        )
    }

    private suspend fun write(phase: BootstrapPhase, detail: String?) {
        store.writeStatus(BootstrapStatus(phase, detail, System.currentTimeMillis()))
    }

    private suspend fun fail(detail: String) {
        try {
            store.writeStatus(BootstrapStatus(BootstrapPhase.FAILED, detail, System.currentTimeMillis()))
        } catch (failure: Exception) {
            Log.e(TAG, "could not record the bootstrap failure", failure)
        }
    }

    private suspend fun cleanup() {
        rootd.withClient { client ->
            for (path in listOf(
                Endpoints.UI_AUTOMATOR_JAR_PATH,
                Endpoints.UI_DUMP_PATH,
                "${Endpoints.TEKIT_DIR}/bootstrap.sh",
            )) {
                try {
                    client.remove(path, recursive = false)
                } catch (failure: RpcException) {
                    Log.w(TAG, "could not remove $path", failure)
                }
            }
        }
    }

    private companion object {
        const val TAG = "teksystemd-bootstrap"
        const val INSTALL_TIMEOUT_MS = 180_000L
        const val INSTALL_POLL_MS = 1_000L
    }
}
