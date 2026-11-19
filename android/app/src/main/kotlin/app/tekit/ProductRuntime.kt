package app.tekit

import android.app.Application
import android.util.Log
import app.tekit.protocol.BootstrapPhase
import app.tekit.protocol.DeviceConfig
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.vpn.AppFilterMode
import app.tekit.vpn.DeviceConfigStore
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnSettings
import app.tekit.vpn.VpnSettingsStore
import app.tekit.vpn.VpnState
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
 * App-side owner of the device configuration. It adopts the bootstrap configuration from eng
 * when the device was installed through the boot installer, and completes the bootstrap handover
 * once the App's own VPN is running.
 */
object ProductRuntime {
    private const val TAG = "ProductRuntime"
    private const val BOOTSTRAP_RETRY_MS = 5_000L

    private lateinit var application: Application
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val store by lazy { DeviceConfigStore(application) }
    private val mutableConfig = MutableStateFlow<DeviceConfig?>(null)
    val config: StateFlow<DeviceConfig?> = mutableConfig.asStateFlow()

    private var started = false

    @Volatile
    private var bootstrapHandled = false

    fun start(application: Application) {
        if (started) return
        started = true
        this.application = application
        scope.launch {
            mutableConfig.value = try {
                store.read()
            } catch (failure: IllegalStateException) {
                Log.e(TAG, "Corrupt device config", failure)
                null
            }
        }
        scope.launch {
            EngConnection.state.map { it.connection is Connection.Connected }.distinctUntilChanged().collect { connected ->
                if (connected && mutableConfig.value == null) adoptBootstrap()
            }
        }
        scope.launch {
            VpnController.state.collect { state ->
                if (state is VpnState.Running) completeBootstrap()
            }
        }
        // The App may start its VPN before eng has observed the installation; keep retrying the
        // handover while the VPN is up instead of waiting for another VPN state change.
        scope.launch {
            while (true) {
                if (VpnController.state.value is VpnState.Running && mutableConfig.value != null &&
                    !bootstrapHandled
                ) {
                    completeBootstrap()
                }
                delay(BOOTSTRAP_RETRY_MS)
            }
        }
    }

    fun apkDir() = DeviceConfigStore.apkDir(application)

    fun save(config: DeviceConfig) {
        store.save(config)
        mutableConfig.value = config
        bootstrapHandled = false
        scope.launch(Dispatchers.IO) { applyVpnDefaults(config) }
    }

    fun clear() {
        store.clear()
        mutableConfig.value = null
        bootstrapHandled = false
    }

    suspend fun reload() {
        mutableConfig.value = withContext(Dispatchers.IO) {
            try {
                store.read()
            } catch (failure: IllegalStateException) {
                Log.e(TAG, "Corrupt device config", failure)
                null
            }
        }
    }

    private suspend fun adoptBootstrap() {
        val config = try {
            EngConnection.call(Methods.EngBootstrapConfig, Unit).config
        } catch (failure: RpcException) {
            if (failure.code != app.tekit.protocol.ErrorCode.NOT_FOUND) {
                Log.w(TAG, "Could not read the bootstrap config", failure)
            }
            return
        }
        Log.i(TAG, "Adopted the bootstrap config for ${config.serverUrl}")
        save(config)
    }

    private suspend fun completeBootstrap() {
        if (bootstrapHandled) return
        mutableConfig.value ?: return
        val status = try {
            EngConnection.call(Methods.EngBootstrapStatus, Unit)
        } catch (failure: RpcException) {
            if (failure.code == app.tekit.protocol.ErrorCode.NOT_FOUND) bootstrapHandled = true
            return
        }
        if (status.phase == BootstrapPhase.COMPLETE) {
            bootstrapHandled = true
            return
        }
        if (status.phase != BootstrapPhase.APP_INSTALLED) return
        try {
            EngConnection.call(Methods.EngBootstrapComplete, Unit)
            bootstrapHandled = true
            Log.i(TAG, "Bootstrap complete")
        } catch (failure: RpcException) {
            Log.w(TAG, "Could not complete bootstrap", failure)
        }
    }

    /**
     * The product proxies exactly the MDM packages. Only fill in the default allow list; a user
     * who changed the filter keeps their choice.
     */
    private fun applyVpnDefaults(config: DeviceConfig) {
        val store = VpnSettingsStore(application)
        val settings = try {
            store.read()
        } catch (failure: IllegalStateException) {
            Log.e(TAG, "Corrupt VPN settings", failure)
            return
        }
        if (settings.mode != AppFilterMode.ALL || settings.packages.isNotEmpty()) return
        val packages = config.vpnPackages.filter { it.isNotBlank() }.distinct()
        if (packages.isEmpty()) return
        try {
            store.save(VpnSettings(settings.version, AppFilterMode.ALLOW, packages))
        } catch (failure: IllegalStateException) {
            Log.e(TAG, "Could not save the default VPN filter", failure)
        }
    }
}
