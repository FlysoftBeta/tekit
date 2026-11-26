package app.tekit

import android.app.Application
import android.util.Log
import app.tekit.protocol.AppConfig
import app.tekit.protocol.BootstrapPhase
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
 * App-side owner of the device configuration. It adopts the bootstrap configuration from teksystemd
 * when the device was installed through the boot installer and finishes the bootstrap handover
 * once the App is attached to the daemon.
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
    private var bootstrapHandled = false

    fun start(application: Application) {
        if (started) return
        started = true
        this.application = application
        scope.launch {
            mutableConfig.value = try {
                store.read()?.let(::withDefaults)
            } catch (failure: IllegalStateException) {
                Log.e(TAG, "Corrupt device config", failure)
                null
            } finally {
                configLoaded.complete(Unit)
            }
        }
        scope.launch {
            SystemdConnection.state
                .map { it.connection is Connection.Connected }
                .distinctUntilChanged()
                .collect { connected ->
                    if (!connected) return@collect
                    configLoaded.await()
                    if (mutableConfig.value == null) adoptBootstrap()
                }
        }
        scope.launch {
            while (true) {
                if (SystemdConnection.state.value.connection is Connection.Connected &&
                    mutableConfig.value != null &&
                    !bootstrapHandled
                ) {
                    completeBootstrap()
                }
                delay(RETRY_MS)
            }
        }
    }

    /** Persists App-side settings such as the mock toggles. */
    suspend fun updateConfig(config: AppConfig) {
        withContext(Dispatchers.IO) { save(config) }
    }

    private fun save(config: AppConfig) {
        val effective = withDefaults(config)
        store.save(effective)
        mutableConfig.value = effective
        bootstrapHandled = false
    }

    /** Certificates delivered by the bootstrap config win; the build-time default fills the gap. */
    private fun withDefaults(config: AppConfig): AppConfig {
        if (config.mitm.certs.isNotEmpty() || BuildConfig.DEFAULT_MITM_PEM.isEmpty()) return config
        return config.copy(
            mitm = MitmConfig(
                listOf(MitmCert("*.changyan.com", BuildConfig.DEFAULT_MITM_PEM)),
            ),
        )
    }

    private suspend fun adoptBootstrap() {
        val config = try {
            withDefaults(SystemdConnection.call(Methods.SystemdBootstrapConfig, Unit).appConfig)
        } catch (failure: RpcException) {
            if (failure.code != ErrorCode.NOT_FOUND) {
                Log.w(TAG, "Could not read the bootstrap config", failure)
            }
            return
        }
        Log.i(TAG, "Adopted the bootstrap config with ${config.catalogs.size} catalog(s)")
        if (mutableConfig.value != config) save(config)
    }

    private suspend fun completeBootstrap() {
        val status = try {
            SystemdConnection.call(Methods.SystemdBootstrapStatus, Unit)
        } catch (failure: RpcException) {
            if (failure.code == ErrorCode.NOT_FOUND) bootstrapHandled = true
            return
        }
        when (status.phase) {
            BootstrapPhase.COMPLETE -> bootstrapHandled = true
            BootstrapPhase.APP_INSTALLED -> try {
                SystemdConnection.call(Methods.SystemdBootstrapComplete, Unit)
                bootstrapHandled = true
                Log.i(TAG, "Bootstrap complete")
            } catch (failure: RpcException) {
                Log.w(TAG, "Could not complete bootstrap", failure)
            }
            BootstrapPhase.FAILED -> Log.w(TAG, "Bootstrap failed: ${status.detail}")
            else -> Unit
        }
    }
}
