package app.tekit

import android.app.Application
import android.util.Log
import app.tekit.protocol.AppConfig
import app.tekit.protocol.DeployPhase
import app.tekit.protocol.DisplayBaselineParams
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmReconcileParams
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.SetUsbDebuggingParams
import app.tekit.protocol.describe
import app.tekit.vpn.AppState
import app.tekit.vpn.AppStateStore
import java.io.IOException
import java.util.EnumSet
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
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

    /** Once-per-process work that needs the daemon; a task leaves the set once it is settled. */
    private enum class StartupTask { HANDOVER, RECONCILE }

    /** Only touched by the connection collector, which runs one [onConnected] at a time. */
    private val pendingTasks = EnumSet.allOf(StartupTask::class.java)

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
            loaded.await()
            SystemdConnection.state
                .map { it.connected }
                .distinctUntilChanged()
                .collectLatest { connected -> if (connected) onConnected() }
        }
    }

    /**
     * Runs on every connect and is cancelled by the next disconnect: adopts the deployment
     * configuration if there is none, re-asserts USB debugging, adopts the display baseline, then
     * retries the pending startup tasks until each is settled.
     */
    private suspend fun onConnected() {
        if (mutableState.value?.config == null) adoptDeploymentConfig()
        ensureUsbDebugging()
        adoptDisplayBaseline()
        while (pendingTasks.isNotEmpty()) {
            for (task in pendingTasks.toList()) {
                val settled = when (task) {
                    StartupTask.HANDOVER -> finishDeploymentHandover()
                    StartupTask.RECONCILE -> reconcileMdm()
                }
                if (settled) pendingTasks.remove(task)
            }
            if (pendingTasks.isNotEmpty()) delay(RETRY_MS)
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
     * on every connect and whenever the toggle changes; a disconnected daemon just means the next
     * connect re-asserts. No-op until the configuration exists.
     */
    private suspend fun ensureUsbDebugging() {
        val enabled = mutableState.value?.config?.usbDebugging ?: return
        try {
            SystemdConnection.call(Methods.SystemdSetUsbDebugging, SetUsbDebuggingParams(enabled))
        } catch (failure: RpcException) {
            Log.w(TAG, "Could not ensure USB debugging = $enabled", failure)
        }
    }

    /**
     * Stores the density teksystemd measured before the last install, or has it measured now when
     * none was ever stored. A failure is retried on the next connect.
     */
    private suspend fun adoptDisplayBaseline() {
        val stored = mutableState.value?.displayBaseDensity
        try {
            val baseline = SystemdConnection.call(
                Methods.SystemdDisplayBaseline,
                DisplayBaselineParams(measure = stored == null),
            ).density
            if (baseline != stored) mutate { it.copy(displayBaseDensity = baseline) }
        } catch (failure: RpcException) {
            if (failure.code != ErrorCode.NOT_FOUND) Log.w(TAG, "Could not adopt the display baseline", failure)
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

    /**
     * Not cancellable: once the file is written, the in-memory state must follow it. The one place a
     * failure to persist the App state becomes an [RpcException]; the message carries the original.
     */
    private suspend fun mutate(transform: (AppState) -> AppState): AppState {
        val updated = withContext(Dispatchers.IO + NonCancellable) {
            writeLock.withLock {
                try {
                    store.update(transform)
                } catch (failure: IOException) {
                    throw RpcException(ErrorCode.IO_ERROR, "could not write the App state: ${failure.describe()}", failure)
                } catch (failure: SecurityException) {
                    throw RpcException(
                        ErrorCode.PERMISSION_DENIED,
                        "could not write the App state: ${failure.describe()}",
                        failure,
                    )
                } catch (failure: IllegalStateException) {
                    throw RpcException(ErrorCode.IO_ERROR, "could not read the App state: ${failure.describe()}", failure)
                }
            }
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
        } catch (failure: RpcException) {
            Log.e(TAG, "Could not persist the deployment config", failure)
        }
    }

    /**
     * Startup reconcile of the OEM databases against this App's ownership. Returns true once it is
     * settled (reconciled or a permanent failure), false while the daemon or rootd is not ready yet
     * so the caller retries. On success the reconciled scope collapses to [AppState.managedApps]: an
     * aborted install that never became managed has had its row deleted. Packages that entered the
     * scope while the call ran belong to installs started since then and stay.
     */
    private suspend fun reconcileMdm(): Boolean {
        val current = mutableState.value
        val sentScope = current?.mdmScope.orEmpty().toSet()
        val result = try {
            SystemdConnection.call(
                Methods.SystemdMdmReconcile,
                MdmReconcileParams(
                    scope = sentScope.sorted(),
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
                mutate { state ->
                    val added = state.mdmScope.filter { it !in sentScope }
                    state.copy(mdmScope = (state.managedApps + added).distinct().sorted())
                }
            } catch (failure: RpcException) {
                Log.e(TAG, "Could not collapse the MDM scope after reconcile", failure)
            }
        }
        Log.i(
            TAG,
            "Reconciled MDM: deleted ${result.deleted}, store ${result.storeRows}, service ${result.serviceRows}",
        )
        return true
    }

    /**
     * Confirms the deployment handover once the configuration is adopted. Returns true once it is
     * settled (confirmed, nothing pending, or a permanent failure), false to retry.
     */
    private suspend fun finishDeploymentHandover(): Boolean {
        if (mutableState.value?.config == null) return false
        val status = try {
            SystemdConnection.call(Methods.SystemdDeployStatus, Unit)
        } catch (failure: RpcException) {
            return when (failure.code) {
                ErrorCode.NOT_FOUND -> {
                    Log.i(TAG, "No deployment record, handover is not pending")
                    true
                }
                ErrorCode.UNAVAILABLE, ErrorCode.DISCONNECTED, ErrorCode.TIMEOUT -> false
                else -> {
                    Log.w(TAG, "Could not read the deployment status", failure)
                    true
                }
            }
        }
        return when (status.phase) {
            DeployPhase.APP_INSTALLED, DeployPhase.COMPLETE -> try {
                SystemdConnection.call(Methods.SystemdDeployComplete, Unit)
                Log.i(TAG, "Deployment handover complete")
                true
            } catch (failure: RpcException) {
                Log.w(TAG, "Could not complete the deployment handover", failure)
                false
            }
            DeployPhase.FAILED -> {
                Log.w(TAG, "Deployment failed: ${status.detail}")
                true
            }
            else -> false
        }
    }
}
