package app.tekit

import android.app.Application
import android.util.Log
import app.tekit.protocol.AppConfig
import app.tekit.protocol.DeployPhase
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Methods
import app.tekit.protocol.MitmCert
import app.tekit.protocol.MitmConfig
import app.tekit.protocol.RpcException
import app.tekit.vpn.DeviceConfigStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * App-side owner of the device configuration. The App's own device-protected `files/device.json`
 * is the source of truth; the deployment record only seeds it once, when the device was installed
 * through the boot installer. After adopting that seed the App finishes the handover so teksystemd
 * can clear the deploy section.
 */
object ProductRuntime {
    private const val TAG = "ProductRuntime"
    private const val RETRY_MS = 5_000L

    private lateinit var application: Application
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val store by lazy { DeviceConfigStore(application) }
    private val mutableConfig = MutableStateFlow<AppConfig?>(null)
    val config: StateFlow<AppConfig?> = mutableConfig.asStateFlow()

    private val configLoaded = CompletableDeferred<Unit>()
    private var started = false

    @Volatile
    private var handoverDone = false

    fun start(application: Application) {
        if (started) return
        started = true
        this.application = application
        scope.launch {
            val local = try {
                store.read()
            } catch (failure: Exception) {
                Log.e(TAG, "Corrupt device config", failure)
                null
            }
            if (local != null) mutableConfig.value = withDefaults(local)
            configLoaded.complete(Unit)
        }
        scope.launch {
            SystemdConnection.state
                .map { it.connection is Connection.Connected }
                .distinctUntilChanged()
                .collect { connected ->
                    if (!connected) return@collect
                    configLoaded.await()
                    if (mutableConfig.value == null) adoptDeploymentConfig()
                }
        }
        scope.launch {
            while (true) {
                if (SystemdConnection.state.value.connection is Connection.Connected &&
                    mutableConfig.value != null &&
                    !handoverDone
                ) {
                    finishDeploymentHandover()
                }
                delay(RETRY_MS)
            }
        }
    }

    /** Persists App-side settings such as the mock toggles. */
    suspend fun updateConfig(config: AppConfig) {
        save(config)
    }

    private suspend fun save(config: AppConfig) {
        val effective = withDefaults(config)
        withContext(Dispatchers.IO) { store.save(effective) }
        mutableConfig.value = effective
    }

    /** Certificates delivered by the deployment config win; the build-time default fills the gap. */
    private fun withDefaults(config: AppConfig): AppConfig {
        if (config.mitm.certs.isNotEmpty() || BuildConfig.DEFAULT_MITM_PEM.isEmpty()) return config
        return config.copy(
            mitm = MitmConfig(
                listOf(MitmCert("*.changyan.com", BuildConfig.DEFAULT_MITM_PEM)),
            ),
        )
    }

    /** Adopts the installer-provided configuration once; afterwards the local file wins forever. */
    private suspend fun adoptDeploymentConfig() {
        val input = try {
            SystemdConnection.call(Methods.SystemdDeployConfig, Unit)
        } catch (failure: RpcException) {
            if (failure.code != ErrorCode.NOT_FOUND) {
                Log.w(TAG, "Could not read the deployment config", failure)
            }
            return
        }
        val config = withDefaults(input.appConfig)
        Log.i(TAG, "Adopted the deployment config with ${config.catalogs.size} catalog(s)")
        save(config)
    }

    private suspend fun finishDeploymentHandover() {
        val status = try {
            SystemdConnection.call(Methods.SystemdDeployStatus, Unit)
        } catch (failure: RpcException) {
            when (failure.code) {
                ErrorCode.NOT_FOUND -> {
                    handoverDone = true
                    Log.i(TAG, "No deployment record, handover is not pending")
                }
                ErrorCode.UNAVAILABLE, ErrorCode.DISCONNECTED, ErrorCode.TIMEOUT -> Unit
                else -> {
                    handoverDone = true
                    Log.w(TAG, "Could not read the deployment status", failure)
                }
            }
            return
        }
        when (status.phase) {
            DeployPhase.APP_INSTALLED, DeployPhase.COMPLETE -> try {
                SystemdConnection.call(Methods.SystemdDeployComplete, Unit)
                handoverDone = true
                Log.i(TAG, "Deployment handover complete")
            } catch (failure: RpcException) {
                Log.w(TAG, "Could not complete the deployment handover", failure)
            }
            DeployPhase.FAILED -> {
                handoverDone = true
                Log.w(TAG, "Deployment failed: ${status.detail}")
            }
            else -> Unit
        }
    }
}
