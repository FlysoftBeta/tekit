package app.tekit.daemon.eng

import android.util.Log
import app.tekit.daemon.common.Framework
import app.tekit.protocol.BootstrapConfig
import app.tekit.protocol.BootstrapPhase
import app.tekit.protocol.BootstrapStatus
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * The autonomous install path used before the App can run. Source of truth is the configuration
 * pushed by the boot installer: bring up the boot network, write tekit into both OEM MDM
 * databases, wait for the user to install tekit from the MDM store, then hand over to the App.
 *
 * The boot network is kept alive after APP_INSTALLED because the App may need it until its own
 * VPN is running; the App confirms the handover with [complete].
 */
internal class EngBootstrap(
    private val scope: CoroutineScope,
    private val mdm: MdmOperations,
) {
    private data class Loaded(val config: BootstrapConfig?, val failure: String?)

    private val loaded = load()
    private val config: BootstrapConfig? get() = loaded.config
    private val loadFailure: String? get() = loaded.failure
    private val mutableStatus = MutableStateFlow(BootstrapStatusFile.readOrNull())
    val status: StateFlow<BootstrapStatus?> = mutableStatus.asStateFlow()

    private val handover = CompletableDeferred<Unit>()
    private val finished = CompletableDeferred<Unit>()
    private var network: BootNetwork? = null

    private fun load(): Loaded = try {
        Loaded(EngBootstrapConfig.read(), null)
    } catch (failure: RpcException) {
        if (failure.code == ErrorCode.NOT_FOUND) {
            Loaded(null, null)
        } else {
            Loaded(null, "invalid bootstrap config: ${failure.message}")
        }
    }

    fun configuration(): BootstrapConfig =
        config ?: throw RpcException(ErrorCode.NOT_FOUND, "this device was not bootstrapped")

    /** Starts bootstrap work when a config exists; safe to call once from the eng main thread. */
    fun start() {
        val config = config ?: run {
            loadFailure?.let { detail -> scope.launch(Dispatchers.IO) { write(BootstrapPhase.FAILED, detail) } }
            return
        }
        scope.launch(Dispatchers.IO) {
            if (alreadyComplete(config)) {
                Log.i(engLogTag, "Bootstrap already complete; keeping the boot network down")
                finished.complete(Unit)
                return@launch
            }
            run(config)
        }
    }

    fun currentStatus(): BootstrapStatus =
        mutableStatus.value ?: throw RpcException(ErrorCode.NOT_FOUND, "bootstrap has not started")

    /** Called by the App once its own VPN owns the MDM traffic. */
    suspend fun complete() {
        val config = configuration()
        val status = mutableStatus.value
            ?: throw RpcException(ErrorCode.UNAVAILABLE, "bootstrap has not started")
        if (status.phase == BootstrapPhase.COMPLETE) return
        if (status.phase != BootstrapPhase.APP_INSTALLED) {
            throw RpcException(
                ErrorCode.BAD_REQUEST,
                "bootstrap is in ${status.phase} and cannot complete yet",
            )
        }
        if (!installed(config.config.selfPackage)) {
            throw RpcException(ErrorCode.NOT_FOUND, "${config.config.selfPackage} is not installed")
        }
        handover.complete(Unit)
        finished.await()
        val failure = mutableStatus.value
        if (failure?.phase == BootstrapPhase.FAILED) {
            throw RpcException(ErrorCode.IO_ERROR, failure.detail ?: "bootstrap failed")
        }
    }

    private suspend fun run(config: BootstrapConfig) {
        try {
            write(BootstrapPhase.STARTING, null)
            if (!installed(config.config.selfPackage)) {
                val server = BootNetwork.start(config.bootNetwork, config.selfApp.md5)
                network = server
                write(BootstrapPhase.NETWORK_READY, null)
            }
            mdm.upsert(config.selfApp)
            write(BootstrapPhase.MDM_WRITTEN, null)
            while (!installed(config.config.selfPackage)) delay(INSTALL_POLL_MS)
            write(BootstrapPhase.APP_INSTALLED, null)
            handover.await()
            closeNetwork()
            write(BootstrapPhase.COMPLETE, null)
        } catch (failure: CancellationException) {
            closeNetwork()
            throw failure
        } catch (failure: Exception) {
            Log.e(engLogTag, "Bootstrap failed", failure)
            closeNetwork()
            write(BootstrapPhase.FAILED, failure.message ?: failure.javaClass.simpleName)
        } finally {
            finished.complete(Unit)
        }
    }

    /** Best-effort cleanup for process shutdown; never changes the reported phase. */
    fun stop() {
        closeNetwork()
    }

    private fun alreadyComplete(config: BootstrapConfig): Boolean {
        val previous = BootstrapStatusFile.readOrNull() ?: return false
        if (previous.phase != BootstrapPhase.COMPLETE) return false
        return installed(config.config.selfPackage)
    }

    private fun installed(packageName: String): Boolean = try {
        Framework.packageUid(packageName, USER_ID)
        true
    } catch (failure: RpcException) {
        false
    }

    @Synchronized
    private fun closeNetwork() {
        val server = network ?: return
        network = null
        try {
            server.close()
        } catch (failure: RpcException) {
            Log.e(engLogTag, "Could not stop the boot network", failure)
        }
    }

    private fun write(phase: BootstrapPhase, detail: String?) {
        val status = BootstrapStatus(phase, detail, System.currentTimeMillis())
        mutableStatus.value = status
        try {
            BootstrapStatusFile.write(status)
        } catch (failure: IOException) {
            Log.e(engLogTag, "Could not write ${Endpoints.BOOTSTRAP_STATUS_PATH}", failure)
        }
    }

    private companion object {
        const val USER_ID = 0
        const val INSTALL_POLL_MS = 1_000L
    }
}
