package app.tekit

import android.app.Application
import android.util.Log
import app.tekit.protocol.AppConfig
import app.tekit.protocol.DeployFailParams
import app.tekit.protocol.DeployPhase
import app.tekit.protocol.DisplayBaselineParams
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.DevicePolicy
import app.tekit.protocol.WireJson
import app.tekit.protocol.describe
import app.tekit.protocol.transient
import app.tekit.vpn.AppState
import app.tekit.vpn.AppStateSource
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
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException

/**
 * App-side owner of `files/app-state.json`: the configuration and the packages tekit installed.
 * The deployment record only seeds the configuration once; afterwards the App's file wins. Every
 * write and the published [state] change together under one lock, so [state] never runs behind
 * or ahead of the file. The VPN service reads the state through [AppStateSource].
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

    /** Work done on every connect; each step is retried while the daemon is not ready. */
    private enum class ConnectTask { CONFIG, POLICY, DISPLAY_BASELINE }

    /** Once-per-process work that needs the daemon; a task leaves the set once it is settled. */
    private enum class StartupTask { HANDOVER, RECONCILE }

    /** Only touched by the connection collector, which runs one [onConnected] at a time. */
    private val pendingStartup = EnumSet.allOf(StartupTask::class.java)

    fun start(application: Application) {
        if (started) return
        started = true
        this.application = application
        ManagedApps.start(application)
        scope.launch(Dispatchers.IO) {
            writeLock.withLock {
                mutableState.value = try {
                    store.read()
                } catch (failure: IllegalStateException) {
                    Log.e(TAG, "Could not read the App state", failure)
                    null
                } catch (failure: IOException) {
                    Log.e(TAG, "Could not back up the App state before its upgrade", failure)
                    null
                }
            }
            AppStateSource.publish(state)
            loaded.complete(Unit)
        }
        scope.launch {
            loaded.await()
            SystemdConnection.state
                .connectedInstances()
                .collectLatest { instance -> if (instance != null) onConnected() }
        }
    }

    /**
     * Runs for every teksystemd instance and is cancelled by the next disconnect or the next
     * instance, which starts it over (the new instance has not seen the connect work): adopts the deployment
     * configuration if there is none, pushes the device policy, adopts the display baseline and
     * runs the pending startup tasks, retrying each until it is settled.
     */
    private suspend fun onConnected() {
        val pendingConnect = EnumSet.allOf(ConnectTask::class.java)
        while (pendingConnect.isNotEmpty() || pendingStartup.isNotEmpty()) {
            for (task in pendingConnect.toList()) {
                val settled = when (task) {
                    ConnectTask.CONFIG -> mutableState.value?.config != null || adoptDeploymentConfig()
                    // The device policy follows the configuration, so it waits for the adoption.
                    ConnectTask.POLICY -> ConnectTask.CONFIG !in pendingConnect && ensurePolicy()
                    ConnectTask.DISPLAY_BASELINE -> adoptDisplayBaseline()
                }
                if (settled) pendingConnect.remove(task)
            }
            for (task in pendingStartup.toList()) {
                val settled = when (task) {
                    StartupTask.HANDOVER -> ConnectTask.CONFIG !in pendingConnect && finishDeploymentHandover()
                    StartupTask.RECONCILE -> ManagedApps.reconcile()
                }
                if (settled) pendingStartup.remove(task)
            }
            if (pendingConnect.isNotEmpty() || pendingStartup.isNotEmpty()) delay(RETRY_MS)
        }
    }

    suspend fun updateConfig(config: AppConfig) {
        update { it.copy(config = config) }
    }

    /**
     * Pushes the device policy teksystemd should hold, derived from the App's configuration. Runs
     * on every connect and whenever a policy field changes. Returns false while the daemon is not
     * ready, so the connect loop retries; nothing to do until the configuration exists.
     */
    private suspend fun ensurePolicy(): Boolean {
        val policy = mutableState.value?.config?.let(::devicePolicy) ?: return true
        return try {
            SystemdConnection.call(Methods.SystemdSetPolicy, policy)
            true
        } catch (failure: RpcException) {
            Log.w(TAG, "Could not push the device policy $policy", failure)
            !failure.code.transient
        }
    }

    private fun devicePolicy(config: AppConfig) = DevicePolicy(
        usbDebugging = config.usbDebugging,
        allowDocumentsUi = config.allowDocumentsUi,
        allowStatusBarExpand = config.allowStatusBarExpand,
        allowBluetooth = config.allowBluetooth,
        alwaysRunApps = config.alwaysRunApps,
        logCollect = config.logCollect,
    )

    /**
     * Stores the density teksystemd measured before the last install, or has it measured now when
     * none was ever stored. Returns false while the daemon is not ready.
     */
    private suspend fun adoptDisplayBaseline(): Boolean {
        val stored = mutableState.value?.displayBaseDensity
        return try {
            val baseline = SystemdConnection.call(
                Methods.SystemdDisplayBaseline,
                DisplayBaselineParams(measure = stored == null),
            ).density
            if (baseline != stored) update { it.copy(displayBaseDensity = baseline) }
            true
        } catch (failure: RpcException) {
            if (failure.code != ErrorCode.NOT_FOUND) Log.w(TAG, "Could not adopt the display baseline", failure)
            !failure.code.transient
        }
    }

    suspend fun updateAppListBlocklist(packages: Collection<String>) {
        update { it.copy(appListBlocklist = packages.distinct().sorted()) }
    }

    /**
     * The one read-modify-write of the App state. Not cancellable: once the file is written, the
     * published state must follow it. The one place a failure to persist the App state becomes an
     * [RpcException]; the message carries the original. A change of the derived [DevicePolicy] is
     * pushed to teksystemd right after the write, whichever caller made it.
     */
    internal suspend fun update(transform: (AppState) -> AppState): AppState {
        val (previous, updated) = write(transform)
        val policy = updated.config?.let(::devicePolicy)
        if (policy != null && previous != policy) {
            ensurePolicy()
        }
        return updated
    }

    /** The policy derived from the state before the write, and the state written. */
    private suspend fun write(transform: (AppState) -> AppState): Pair<DevicePolicy?, AppState> =
        withContext(Dispatchers.IO + NonCancellable) {
            writeLock.withLock {
                val previous = mutableState.value?.config?.let(::devicePolicy)
                val updated = try {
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
                mutableState.value = updated
                previous to updated
            }
        }

    /**
     * Adopts the installer-provided configuration once; afterwards the local file wins forever. The
     * seed reaches the App undecoded: a seed this App cannot read fails the deployment, so the
     * installer reports it. Returns false while the daemon is not ready.
     */
    private suspend fun adoptDeploymentConfig(): Boolean {
        val input = try {
            SystemdConnection.call(Methods.SystemdDeployConfig, Unit)
        } catch (failure: RpcException) {
            if (failure.code != ErrorCode.NOT_FOUND) {
                Log.w(TAG, "Could not read the deployment config", failure)
            }
            return !failure.code.transient
        }
        val config = try {
            WireJson.json.decodeFromJsonElement(AppConfig.serializer(), input.appConfig)
        } catch (failure: SerializationException) {
            return rejectDeploymentConfig("the App cannot read deploy.appConfig: ${failure.describe()}")
        }
        try {
            update { it.copy(config = config) }
            Log.i(TAG, "Adopted the deployment config")
        } catch (failure: RpcException) {
            Log.e(TAG, "Could not persist the deployment config", failure)
        }
        return true
    }

    /** Fails the deployment with [detail]; false while the daemon is not ready. */
    private suspend fun rejectDeploymentConfig(detail: String): Boolean {
        Log.e(TAG, "Rejecting the deployment: $detail")
        return try {
            SystemdConnection.call(Methods.SystemdDeployFail, DeployFailParams(detail))
            true
        } catch (failure: RpcException) {
            Log.w(TAG, "Could not fail the deployment", failure)
            !failure.code.transient
        }
    }

    /**
     * Confirms the deployment handover once the configuration is adopted; [onConnected] runs it only
     * after the adoption settled. Returns true once it is settled (confirmed, nothing pending, or a
     * permanent failure), false to retry.
     */
    private suspend fun finishDeploymentHandover(): Boolean {
        val status = try {
            SystemdConnection.call(Methods.SystemdDeployStatus, Unit)
        } catch (failure: RpcException) {
            return when {
                failure.code == ErrorCode.NOT_FOUND -> {
                    Log.i(TAG, "No deployment record, handover is not pending")
                    true
                }
                failure.code.transient -> false
                else -> {
                    Log.w(TAG, "Could not read the deployment status", failure)
                    true
                }
            }
        }
        return when (status.phase) {
            DeployPhase.APP_INSTALLED, DeployPhase.COMPLETE -> if (mutableState.value?.config == null) {
                // Completing would drop the deployment input the App has not stored.
                Log.e(TAG, "Not completing the handover: the deployment config was not stored")
                true
            } else {
                try {
                    SystemdConnection.call(Methods.SystemdDeployComplete, Unit)
                    Log.i(TAG, "Deployment handover complete")
                    true
                } catch (failure: RpcException) {
                    Log.w(TAG, "Could not complete the deployment handover", failure)
                    false
                }
            }
            DeployPhase.FAILED -> {
                Log.w(TAG, "Deployment failed: ${status.detail}")
                true
            }
            else -> false
        }
    }
}

/** The state without [removed] in the always-run list; the packages left the managed set. */
internal fun AppState.withoutAlwaysRun(removed: Collection<String>): AppState {
    val current = config ?: return this
    return copy(config = current.copy(alwaysRunApps = current.alwaysRunApps - removed.toSet()))
}
