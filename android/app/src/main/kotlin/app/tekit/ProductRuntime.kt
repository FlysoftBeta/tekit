package app.tekit

import android.app.Application
import android.util.Log
import app.tekit.protocol.AppConfig
import app.tekit.protocol.DeployPhase
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmReconcileParams
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.SetUsbDebuggingParams
import app.tekit.vpn.AppState
import app.tekit.vpn.AppStateStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * App-side owner of `files/app-state.json`: the configuration and the packages tekit installed.
 * The deployment record only seeds the configuration once; afterwards the App's file wins.
 */
object ProductRuntime {
    private const val TAG = "ProductRuntime"
    private const val RETRY_MS = 5_000L

    private lateinit var application: Application
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val store by lazy { AppStateStore(application) }
    private val writeLock = Mutex()

    private val mutableState = MutableStateFlow<AppState?>(null)
    val state: StateFlow<AppState?> = mutableState.asStateFlow()
    val config: StateFlow<AppConfig?> = state
        .map { it?.config }
        .stateIn(scope, SharingStarted.Eagerly, null)

    private val loaded = CompletableDeferred<Unit>()
    private var started = false

    @Volatile
    private var handoverDone = false

    @Volatile
    private var reconcileDone = false

    fun start(application: Application) {
        if (started) return
        started = true
        this.application = application
        scope.launch {
            val local = try {
                store.read()
            } catch (failure: Exception) {
                Log.e(TAG, "Corrupt App state", failure)
                null
            }
            if (local != null) mutableState.value = local
            loaded.complete(Unit)
        }
        scope.launch {
            SystemdConnection.state
                .map { it.connection is Connection.Connected }
                .distinctUntilChanged()
                .collect { connected ->
                    if (!connected) return@collect
                    loaded.await()
                    if (mutableState.value?.config == null) adoptDeploymentConfig()
                }
        }
        scope.launch {
            while (true) {
                if (SystemdConnection.state.value.connection is Connection.Connected &&
                    mutableState.value?.config != null &&
                    !handoverDone
                ) {
                    finishDeploymentHandover()
                }
                delay(RETRY_MS)
            }
        }
        scope.launch {
            loaded.await()
            while (!reconcileDone) {
                if (SystemdConnection.state.value.connection is Connection.Connected && reconcileMdm()) {
                    reconcileDone = true
                } else {
                    delay(RETRY_MS)
                }
            }
        }
        scope.launch {
            SystemdConnection.state
                .map { it.connection is Connection.Connected }
                .distinctUntilChanged()
                .collect { connected ->
                    if (!connected) return@collect
                    loaded.await()
                    ensureUsbDebugging()
                }
        }
    }

    suspend fun updateConfig(config: AppConfig) {
        val previous = mutableState.value?.config
        mutate { it.copy(config = config) }
        if (previous?.usbDebugging != config.usbDebugging) {
            ensureUsbDebugging()
        }
    }

    /**
     * Re-asserts the USB-debugging state teksystemd should hold, from the App's configuration. Runs
     * at startup (once connected) and whenever the toggle changes; a disconnected daemon just means
     * the next connect re-asserts. No-op until the configuration exists.
     */
    private suspend fun ensureUsbDebugging() {
        val enabled = mutableState.value?.config?.usbDebugging ?: return
        try {
            SystemdConnection.call(Methods.SystemdSetUsbDebugging, SetUsbDebuggingParams(enabled))
        } catch (failure: RpcException) {
            Log.w(TAG, "Could not ensure USB debugging = $enabled", failure)
        }
    }

    suspend fun updateManagedApps(packages: List<String>) {
        mutate { it.copy(managedApps = packages.distinct().sorted()) }
    }

    /** Claims [packageName] in the MDM scope before an install writes its row. */
    suspend fun addMdmScope(packageName: String) {
        mutate { it.copy(mdmScope = (it.mdmScope + packageName).distinct().sorted()) }
    }

    /** Releases [packageName] from the MDM scope after its row is removed. */
    suspend fun removeMdmScope(packageName: String) {
        mutate { it.copy(mdmScope = (it.mdmScope - packageName).distinct().sorted()) }
    }

    suspend fun updateAppListBlocklist(packages: Collection<String>) {
        mutate { it.copy(appListBlocklist = packages.distinct().sorted()) }
    }

    private suspend fun mutate(transform: (AppState) -> AppState): AppState {
        val updated = withContext(Dispatchers.IO) {
            writeLock.withLock { store.update(transform) }
        }
        mutableState.value = updated
        return updated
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
        val config = input.appConfig
        try {
            mutate { it.copy(config = config) }
            Log.i(TAG, "Adopted the deployment config with ${config.catalogs.size} catalog(s)")
            ensureUsbDebugging()
        } catch (failure: Exception) {
            Log.e(TAG, "Could not persist the deployment config", failure)
        }
    }

    /**
     * Startup reconcile of the OEM databases against this App's ownership. Returns true once it is
     * done (reconciled or a permanent failure), false while the daemon or rootd is not ready yet so
     * the caller retries. On success the scope collapses to [AppState.managedApps]: any in-flight or
     * aborted install that never became managed has had its row deleted.
     */
    private suspend fun reconcileMdm(): Boolean {
        val current = mutableState.value
        val result = try {
            SystemdConnection.call(
                Methods.SystemdMdmReconcile,
                MdmReconcileParams(
                    scope = current?.mdmScope.orEmpty(),
                    managed = current?.managedApps.orEmpty(),
                ),
            )
        } catch (failure: RpcException) {
            return when (failure.code) {
                ErrorCode.UNAVAILABLE, ErrorCode.DISCONNECTED, ErrorCode.TIMEOUT -> false
                else -> {
                    Log.w(TAG, "Could not reconcile the MDM databases", failure)
                    true
                }
            }
        }
        if (result.missing.isNotEmpty()) {
            Log.w(TAG, "Managed packages missing an MDM row: ${result.missing}")
        }
        if (mutableState.value != null) {
            try {
                mutate { it.copy(mdmScope = it.managedApps) }
            } catch (failure: Exception) {
                Log.e(TAG, "Could not collapse the MDM scope after reconcile", failure)
            }
        }
        Log.i(
            TAG,
            "Reconciled MDM: deleted ${result.deleted}, store ${result.storeRows}, service ${result.serviceRows}",
        )
        return true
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
