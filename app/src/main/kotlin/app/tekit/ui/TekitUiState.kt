package app.tekit.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.annotation.StringRes
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.tekit.ipc.DaemonStreamWriteException
import app.tekit.primary.AppliedDisplayTrial
import app.tekit.primary.DisplayBaseline
import app.tekit.primary.DisplayTrialCleanupException
import app.tekit.primary.ProductRuntime
import app.tekit.R
import app.tekit.primary.apps.InstallPackageException
import app.tekit.primary.apps.SystemApp
import app.tekit.primary.apps.SystemApps
import app.tekit.primary.update.VolumeRequest
import app.tekit.logs.LogContentProvider
import app.tekit.logs.LogEvent
import app.tekit.logs.LogFilter
import app.tekit.logs.LogLines
import app.tekit.logs.LogView
import app.tekit.protocol.AppListChangeKey
import app.tekit.protocol.AppListPlan
import app.tekit.protocol.Endpoints
import app.tekit.protocol.MdmApps
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import app.tekit.state.AppConfig
import app.tekit.vpn.LocalAdminController
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnState
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The dialog's presentation of an open density trial. */
internal data class DensityTrial(
    val applied: AppliedDisplayTrial,
    val percent: Int,
)

internal enum class AppsTab { MINE, OUTSIDE, SYSTEM }

/** The OEM application-list update, from the fetch to the applied result. */
internal sealed interface AppListUpdateState {
    data object Idle : AppListUpdateState

    /** Fetching the OEM list and asking the daemon for a plan. */
    class Planning(val generation: Long) : AppListUpdateState {
        var fetchJob: Job? = null
    }

    /** The planned changes wait for the user; [blocklistError] is the last blocklist save failure. */
    data class Review(
        val plan: AppListPlan,
        val request: Planning,
        val blocklistError: String? = null,
    ) : AppListUpdateState

    data object PlanExpired : AppListUpdateState

    /** Writing the selected changes; nothing is left to review. */
    data object Applying : AppListUpdateState

    data class Done(val message: String) : AppListUpdateState

    data class Failed(val message: String) : AppListUpdateState

    val requestInProgress: Planning?
        get() = when (this) {
            is Planning -> this
            is Review -> request
            else -> null
        }

    fun expirePlan(generation: Long?): AppListUpdateState {
        val request = requestInProgress ?: return this
        return if (request.generation == generation) this else PlanExpired
    }

    fun acceptsPlan(request: Planning, generation: Long?): Boolean =
        requestInProgress === request && request.generation == generation
}

internal enum class SystemAppOperation(
    @StringRes val success: Int,
    @StringRes private val failed: Int,
    @StringRes private val unconfirmed: Int,
) {
    INSTALL(
        R.string.msg_system_app_installed,
        R.string.msg_system_app_install_failed,
        R.string.msg_system_app_install_unconfirmed,
    ),
    UPDATE(
        R.string.msg_system_app_updated,
        R.string.msg_system_app_update_failed,
        R.string.msg_system_app_update_unconfirmed,
    ),
    UNINSTALL(
        R.string.msg_system_app_uninstalled,
        R.string.msg_system_app_uninstall_failed,
        R.string.msg_system_app_uninstall_unconfirmed,
    );

    @StringRes
    fun failureMessage(failure: Exception): Int {
        val rpc = when (failure) {
            is RpcException -> failure
            is DaemonStreamWriteException ->
                if (failure.inputRejected) null else failure.callFailure as? RpcException
            else -> null
        }
        return if (rpc?.code?.mayHaveExecuted == true) unconfirmed else failed
    }
}

/**
 * The Compose-side owner of transient screen state and of every user action.
 *
 * The product state itself stays in [ProductRuntime]; this class only tracks what is local to a
 * running UI: the operation lock, the density baseline/trial, the Apps tab and its system
 * catalogue, the application-list review and the last removal failure list.
 * All blocking runtime calls run on [Dispatchers.IO], while published state writes stay on the
 * Main-dispatcher [scope].
 */
@Stable
internal class TekitUiState(
    private val runtime: ProductRuntime,
    private val context: Context,
    private val scope: CoroutineScope,
    private val snackbar: SnackbarHostState,
) {
    var busy by mutableStateOf(false)
        private set

    var appsTab by mutableStateOf(AppsTab.MINE)
        private set

    var appsCatalogue by mutableStateOf<MdmApps?>(null)
        private set

    var systemLoading by mutableStateOf(false)
        private set

    var systemError by mutableStateOf<String?>(null)
        private set

    /** Packages whose system-app install or uninstall is running. */
    var systemBusy by mutableStateOf<Set<String>>(emptySet())
        private set

    var appListUpdate by mutableStateOf<AppListUpdateState>(AppListUpdateState.Idle)
        private set

    var densityPercent by mutableStateOf<Int?>(null)
        private set

    private var densityBaseline: DisplayBaseline? = null
    private var densityGeneration: Long? = null

    var densityUnavailable by mutableStateOf(false)
        private set

    var trial by mutableStateOf<DensityTrial?>(null)
        private set

    var removalFailure by mutableStateOf<RemovalFailure?>(null)
        private set

    /** The volume the running update waits for; null when no picker is open. */
    var volumeRequest by mutableStateOf<VolumeRequest?>(null)
        private set

    private var pendingVolume: CompletableDeferred<File?>? = null

    /** Invalidates a system-app read whose reply arrives after a newer one or a disconnect. */
    private var systemLoadGeneration = 0

    fun onDaemonSessionChanged(generation: Long?) {
        expireAppListPlan(runtime.daemonGeneration)
        densityGeneration = generation
        densityBaseline = null
        densityPercent = null
        densityUnavailable = false
        trial = null
        systemLoadGeneration++
        appsCatalogue = null
        systemLoading = false
        systemError = null
        systemBusy = emptySet()
        if (generation != null) {
            loadDensityBaseline(generation)
            loadSystemApps()
        }
    }

    fun refresh() {
        runtime.refresh()
    }

    fun repairPermissions() {
        if (!runtime.repairPermissions()) {
            showMessage(context.getString(R.string.msg_daemon_not_connected))
        }
    }

    fun disableVpn() {
        runtime.disableVpn()
    }

    fun reloadVpn() {
        runtime.reloadVpn()
    }

    /**
     * Opens the OEM admin login through the daemon for a five-minute local-admin window.
     *
     * The login must be started by uid 1000 with `am start -W`, so a connected daemon is required.
     * The window opens first because the login's initial requests have to be answered locally.
     */
    fun startLocalAdmin(vpnRunning: Boolean) {
        if (!vpnRunning) {
            showMessage(context.getString(R.string.device_local_admin_vpn_off))
            return
        }
        if (!runtime.daemonReady) {
            showMessage(context.getString(R.string.device_local_admin_needs_daemon))
            return
        }
        LocalAdminController.activate()
        scope.launch {
            try {
                withContext(Dispatchers.IO) { runtime.startOemActivity(MDM_ADMIN_LOGIN_ACTIVITY) }
                showMessage(context.getString(R.string.device_local_admin_started))
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                showMessage(context.getString(R.string.device_local_admin_failed, failure.describe()))
            }
        }
    }

    fun captureLogNow() {
        scope.launch {
            try {
                withContext(Dispatchers.IO) { runtime.captureLogNow() }
                showMessage(context.getString(R.string.msg_log_saved))
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                showMessage(failure.message ?: context.getString(R.string.msg_log_save_failed))
            }
        }
    }

    fun clearLogs() {
        scope.launch {
            try {
                withContext(Dispatchers.IO) { runtime.clearLogs() }
                showMessage(context.getString(R.string.msg_log_cleared))
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                showMessage(context.getString(R.string.msg_log_clear_failed, failure.describe()))
            }
        }
    }

    suspend fun logView(filter: LogFilter): LogView = runtime.logView(filter)

    fun logLines(): LogLines = runtime.logLines

    fun setLogFilter(filter: LogFilter) {
        scope.launch {
            try {
                withContext(Dispatchers.IO) { runtime.setLogFilter(filter) }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                showMessage(failure.message ?: context.getString(R.string.msg_config_save_failed))
            }
        }
    }

    /** Opens the lines of one event as plain text in the app the user picks. */
    fun openLogExternally(event: LogEvent) {
        val error = try {
            context.startActivity(
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(LogContentProvider.uriOf(event), LogContentProvider.MIME_TYPE)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
            )
            return
        } catch (failure: ActivityNotFoundException) {
            context.getString(R.string.msg_log_no_viewer)
        } catch (failure: RuntimeException) {
            context.getString(R.string.msg_log_open_failed, failure.describe())
        }
        scope.launch { showMessage(error) }
    }

    fun adjustDensity(delta: Int) {
        if (busy || trial != null) return
        val current = densityPercent ?: return
        densityPercent = DensityPercent.clamp(current + delta)
    }

    fun applyDensity() {
        if (busy || trial != null) return
        val generation = densityGeneration ?: return
        busy = true
        scope.launch {
            try {
                val baseline = densityBaseline ?: runtime.displayBaseline(generation)
                if (!isCurrentDensitySession(generation)) return@launch
                showDensityBaseline(baseline)
                if (baseline == null) {
                    showMessage(runtime.lastError ?: ProductRuntime.NEEDS_DAEMON)
                    return@launch
                }
                val percent = checkNotNull(densityPercent)
                val target = DensityPercent.targetDensity(baseline.density, percent)
                val applied = runtime.tryDisplayDensity(baseline, target)
                if (isCurrentDensitySession(generation)) trial = DensityTrial(applied, percent)
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: DisplayTrialCleanupException) {
                val message = failure.startFailure.message ?: context.getString(R.string.msg_density_failed)
                showMessage(
                    context.getString(R.string.msg_density_clear_failed, message, failure.cleanupFailure.describe()),
                )
            } catch (failure: Exception) {
                showMessage(failure.message ?: context.getString(R.string.msg_density_failed))
            } finally {
                busy = false
            }
        }
    }

    fun confirmTrial(trial: DensityTrial) = finishTrial(trial, R.string.msg_density_confirm_failed) {
        if (runtime.confirmDisplayTrial(trial.applied)) {
            showMessage(context.getString(R.string.msg_density_confirmed))
        }
    }

    fun cancelTrial(trial: DensityTrial) = finishTrial(trial, R.string.msg_density_cancel_failed) {
        if (runtime.cancelDisplayTrial(trial.applied)) restoreDensity(trial.applied)
    }

    private fun finishTrial(
        trial: DensityTrial,
        @StringRes failedMessage: Int,
        command: suspend () -> Unit,
    ) {
        if (this.trial !== trial) return
        this.trial = null
        busy = true
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                command()
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                restoreDensity(trial.applied)
                showMessage(failure.message ?: context.getString(failedMessage))
            } finally {
                busy = false
            }
        }
    }

    /** Called when the activity is destroyed with a trial still open. */
    fun cancelTrialOnExit() {
        val current = trial ?: return
        trial = null
        runtime.cancelDisplayTrialOnExit(current.applied)
    }

    fun updateConfig(block: (AppConfig) -> AppConfig) {
        scope.launch {
            try {
                withContext(Dispatchers.IO) { runtime.updateConfig(block) }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                showMessage(failure.message ?: context.getString(R.string.msg_config_save_failed))
            }
        }
    }

    /**
     * Saves the process-lookup switch and, while the VPN runs, reloads the kernel so the owner
     * resolver takes effect. The rewriter reads the other network switches per request.
     */
    fun setFindProcess(enabled: Boolean) {
        scope.launch {
            try {
                withContext(Dispatchers.IO) { runtime.updateConfig { it.copy(findProcess = enabled) } }
                if (VpnController.state.value is VpnState.Running) VpnController.reload(context)
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                showMessage(failure.message ?: context.getString(R.string.msg_config_save_failed))
            }
        }
    }

    fun uninstallOutside(packageName: String) = runOutsideOperation(
        packageName,
        success = R.string.msg_outside_uninstall_done,
        failureMessage = R.string.msg_outside_uninstall_failed,
        uncertain = R.string.msg_outside_uninstall_unknown,
    ) { runtime.uninstallOutsidePackage(packageName) }

    fun deleteOutsideRegistration(packageName: String) = runOutsideOperation(
        packageName,
        success = R.string.msg_outside_delete_done,
        failureMessage = R.string.msg_outside_delete_failed,
        uncertain = R.string.msg_outside_delete_unknown,
    ) { runtime.deleteOutsideRegistration(packageName) }

    private fun runOutsideOperation(
        packageName: String,
        @StringRes success: Int,
        @StringRes failureMessage: Int,
        @StringRes uncertain: Int,
        operation: suspend () -> Unit,
    ) {
        if (appsCatalogue == null || busy || systemBusy.isNotEmpty()) return
        busy = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { operation() }
                showMessage(context.getString(success, packageName))
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: InstallPackageException) {
                showMessage(failure.message ?: failure.describe())
            } catch (failure: Exception) {
                val message = if (failure is RpcException && failure.code.mayHaveExecuted) {
                    uncertain
                } else {
                    failureMessage
                }
                showMessage(context.getString(message, failure.describe()))
            } finally {
                busy = false
                loadSystemApps()
            }
        }
    }

    fun selectAppsTab(tab: AppsTab) {
        if (appsTab == tab) return
        appsTab = tab
        // A read started by the daemon attach already covers this tab.
        if (tab != AppsTab.MINE && !systemLoading) loadSystemApps()
    }

    /**
     * Reads the OEM catalogue through the daemon. A reply whose read was superseded by a newer read
     * or by a disconnect is dropped instead of replacing the current list.
     */
    fun loadSystemApps() {
        val generation = ++systemLoadGeneration
        appsCatalogue = null
        systemLoading = true
        systemError = null
        // Start on the caller so the refresh pins the ready session for this request.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val catalogue = runtime.refreshAppsCatalogue() ?: return@launch
                if (generation == systemLoadGeneration) appsCatalogue = catalogue
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                if (generation == systemLoadGeneration) {
                    systemError = failure.describe()
                }
            } finally {
                if (generation == systemLoadGeneration) systemLoading = false
            }
        }
    }

    fun installSystemApp(app: SystemApp) = runSystemAppOperation(app, SystemAppOperation.INSTALL) {
        SystemApps.install(runtime, app)
    }

    fun updateSystemApp(app: SystemApp) = runSystemAppOperation(app, SystemAppOperation.UPDATE) {
        SystemApps.install(runtime, app)
    }

    fun uninstallSystemApp(app: SystemApp) = runSystemAppOperation(app, SystemAppOperation.UNINSTALL) {
        SystemApps.uninstall(runtime, app.row.packageName)
    }

    private fun runSystemAppOperation(
        app: SystemApp,
        operation: SystemAppOperation,
        run: suspend () -> Unit,
    ) {
        val packageName = app.row.packageName
        if (!runtime.daemonReady) {
            showMessage(ProductRuntime.NEEDS_DAEMON)
            return
        }
        if (appsCatalogue == null || busy || packageName in systemBusy) return
        busy = true
        systemBusy = systemBusy + packageName
        scope.launch {
            try {
                withContext(Dispatchers.IO) { run() }
                showMessage(context.getString(operation.success, app.displayName()))
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                showMessage(
                    context.getString(
                        operation.failureMessage(failure),
                        app.displayName(),
                        failure.describe(),
                    ),
                )
            } finally {
                systemBusy = systemBusy - packageName
                busy = false
            }
            loadSystemApps()
        }
    }

    /** Fetches the OEM list and either opens the review or applies an empty plan at once. */
    fun startAppListUpdate() {
        if (busy) return
        val generation = runtime.daemonGeneration
        expireAppListPlan(generation)
        if (generation == null) {
            if (appListUpdate == AppListUpdateState.PlanExpired) return
            appListUpdate = AppListUpdateState.Failed(
                context.getString(R.string.apps_update_list_daemon_required),
            )
            return
        }
        if (appListUpdate is AppListUpdateState.Review ||
            appListUpdate is AppListUpdateState.Planning ||
            appListUpdate == AppListUpdateState.Applying
        ) {
            return
        }
        val request = AppListUpdateState.Planning(generation)
        appListUpdate = request
        val fetch = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val plan = withContext(Dispatchers.IO) { runtime.appListPlan() }
                if (!acceptsAppListPlan(request)) return@launch
                if (plan.entries.isEmpty()) {
                    applyAppListPlan(plan, emptyList())
                } else {
                    appListUpdate = AppListUpdateState.Review(plan, request)
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                if (acceptsAppListPlan(request)) {
                    appListUpdate = AppListUpdateState.Failed(
                        context.getString(R.string.apps_update_list_failed, failure.describe()),
                    )
                }
            } finally {
                request.fetchJob = null
            }
        }
        request.fetchJob = fetch
        fetch.start()
    }

    private fun expireAppListPlan(generation: Long?) {
        val previous = appListUpdate
        val current = previous.expirePlan(generation)
        if (current !== previous) {
            appListUpdate = current
            previous.requestInProgress?.fetchJob?.cancel()
        }
    }

    private fun acceptsAppListPlan(request: AppListUpdateState.Planning): Boolean {
        val generation = runtime.daemonGeneration
        expireAppListPlan(generation)
        return appListUpdate.acceptsPlan(request, generation)
    }

    /** Saves [packages] as the blocklist; a failure stays inside the open review. */
    fun saveAppListBlocklist(request: AppListUpdateState.Planning, packages: Set<String>) {
        if (!acceptsAppListPlan(request)) return
        scope.launch {
            val error = try {
                withContext(Dispatchers.IO) { runtime.updateAppListBlocklist(packages) }
                null
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                context.getString(R.string.apps_update_list_blocklist_failed, failure.describe())
            }
            if (!acceptsAppListPlan(request)) return@launch
            val review = appListUpdate as? AppListUpdateState.Review ?: return@launch
            appListUpdate = review.copy(blocklistError = error)
        }
    }

    fun applyAppList(request: AppListUpdateState.Planning, selected: Set<AppListChangeKey>) {
        if (!acceptsAppListPlan(request)) return
        val review = appListUpdate as? AppListUpdateState.Review ?: return
        applyAppListPlan(review.plan, selected.toList())
    }

    private fun applyAppListPlan(plan: AppListPlan, selected: List<AppListChangeKey>) {
        if (busy) {
            appListUpdate = AppListUpdateState.Failed(
                context.getString(R.string.apps_update_list_busy),
            )
            return
        }
        busy = true
        appListUpdate = AppListUpdateState.Applying
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { runtime.appListApply(plan, selected) }
                appListUpdate = AppListUpdateState.Done(
                    context.getString(
                        R.string.apps_update_list_synced,
                        result.inserted,
                        result.updated,
                        result.deleted,
                    ),
                )
                loadSystemApps()
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                appListUpdate = AppListUpdateState.Failed(
                    context.getString(R.string.apps_update_list_failed, failure.describe()),
                )
            } finally {
                busy = false
            }
        }
    }

    fun dismissAppListUpdate(request: AppListUpdateState.Planning) {
        if (!acceptsAppListPlan(request)) return
        if (appListUpdate !is AppListUpdateState.Review) return
        appListUpdate = AppListUpdateState.Done(
            context.getString(R.string.apps_update_list_cancelled),
        )
    }

    /**
     * Installs the update package [file] (a whole `*.tar.zst` or its first volume). The selected
     * file stays where it is: `SelfUpdate` reads it in place and asks for the following volumes
     * through [volumeRequest] when the stream crosses a volume boundary.
     */
    fun updatePackage(file: File) {
        if (busy) return
        if (!runtime.daemonReady) {
            showMessage(ProductRuntime.NEEDS_DAEMON)
            return
        }
        busy = true
        scope.launch {
            var volumeDirectory = file.parentFile
            try {
                val status = withContext(Dispatchers.IO) {
                    runtime.updateSelf(file) { number ->
                        val picked = awaitVolume(number, volumeDirectory)
                        volumeDirectory = picked.parentFile
                        picked
                    }
                }
                showMessage(updateResultLabel(context, status))
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: RpcException) {
                // An executed request keeps INSTALLING; the message must not claim it definitely failed.
                val message = if (failure.code.mayHaveExecuted) {
                    R.string.msg_update_unknown_reason
                } else {
                    R.string.msg_update_failed_reason
                }
                showMessage(context.getString(message, failure.describe()))
            } catch (failure: Exception) {
                showMessage(context.getString(R.string.msg_update_failed_reason, failure.describe()))
            } finally {
                busy = false
                clearVolumeRequest()
            }
        }
    }

    /** Answers the open [volumeRequest]; null cancels the update. */
    fun provideVolume(file: File?) {
        pendingVolume?.complete(file)
    }

    /**
     * Blocks the unpacking thread until the user picks volume [number] (2 is `.01`), or throws
     * when the picker is dismissed. The request is shown by the Compose shell.
     */
    private suspend fun awaitVolume(number: Int, directory: File?): File {
        val answer = CompletableDeferred<File?>()
        // runBlocking below blocks the unpacking thread; a destroyed UI must not leave it waiting.
        val watcher = scope.coroutineContext[Job]?.invokeOnCompletion { answer.cancel() }
        try {
            withContext(Dispatchers.Main) {
                pendingVolume = answer
                volumeRequest = VolumeRequest(number, directory)
            }
            val file = try {
                answer.await()
            } finally {
                withContext(NonCancellable + Dispatchers.Main) {
                    pendingVolume = null
                    volumeRequest = null
                }
            }
            return file ?: throw IllegalArgumentException(
                context.getString(R.string.msg_update_volume_cancelled, number),
            )
        } finally {
            watcher?.dispose()
        }
    }

    private fun clearVolumeRequest() {
        pendingVolume?.complete(null)
        pendingVolume = null
        volumeRequest = null
    }

    fun stopDaemon() {
        if (busy) return
        busy = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { runtime.stopDaemon() }
                showMessage(context.getString(R.string.msg_daemon_stopped))
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                showMessage(failure.message ?: context.getString(R.string.msg_daemon_stop_failed))
            } finally {
                busy = false
            }
        }
    }

    /** Removes the main-user Companion; the managed profile stays. */
    fun removeCompanion() {
        if (busy) return
        if (!runtime.daemonReady) {
            showMessage(context.getString(R.string.msg_daemon_not_connected))
            return
        }
        busy = true
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { runtime.removeCompanion() }
                if (result.failures.isEmpty()) {
                    showMessage(RemovalAction.REMOVE_COMPANION.successMessage)
                } else {
                    removalFailure = RemovalFailure.CompanionRemove(result)
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                showMessage(RemovalAction.REMOVE_COMPANION.failureMessage(failure))
            } finally {
                busy = false
            }
        }
    }

    /**
     * Records the setup intent PENDING and drives the handshake whose policy push and permission
     * read request `companion.setup` through the runtime. The Maintenance page offers explicit setup
     * for every recorded intent.
     */
    fun retryCompanionSetup() {
        if (busy) return
        if (!runtime.daemonAttached) {
            showMessage(context.getString(R.string.msg_daemon_not_connected))
            return
        }
        busy = true
        scope.launch {
            try {
                val started = withContext(Dispatchers.IO) { runtime.retryCompanionSetup() }
                showMessage(
                    if (started) {
                        "已发起域外 Companion 设置"
                    } else {
                        runtime.lastError ?: "无法发起域外 Companion 设置"
                    },
                )
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                showMessage("重试域外 Companion 设置失败：${failure.describe()}")
            } finally {
                busy = false
            }
        }
    }

    /** Deletes the current managed profile, which also removes this App. */
    fun deleteManagedProfile() {
        if (busy) return
        if (!runtime.daemonReady) {
            showMessage(context.getString(R.string.msg_daemon_not_connected))
            return
        }
        busy = true
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { runtime.deleteManagedProfile() }
                if (result.failures.isEmpty()) {
                    showMessage(RemovalAction.DELETE_MANAGED_PROFILE.successMessage)
                } else {
                    removalFailure = RemovalFailure.ManagedProfileDelete(result)
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                showMessage(RemovalAction.DELETE_MANAGED_PROFILE.failureMessage(failure))
            } finally {
                busy = false
            }
        }
    }

    fun dismissRemovalFailure() {
        removalFailure = null
    }

    private fun restoreDensity(trial: AppliedDisplayTrial) {
        if (isCurrentDensitySession(trial.baseline.generation)) {
            densityPercent = DensityPercent.percentOf(trial.baseline.density, trial.previousDensity)
        }
    }

    private fun isCurrentDensitySession(generation: Long): Boolean =
        generation == densityGeneration && generation == runtime.snapshot.daemonGeneration

    private fun loadDensityBaseline(generation: Long) {
        scope.launch {
            val baseline = try {
                runtime.displayBaseline(generation)
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                null
            }
            if (isCurrentDensitySession(generation)) showDensityBaseline(baseline)
        }
    }

    private fun showDensityBaseline(baseline: DisplayBaseline?) {
        densityBaseline = baseline
        densityUnavailable = baseline == null
        if (baseline != null && densityPercent == null) {
            densityPercent = DensityPercent.percentOf(
                baseline.density,
                context.resources.displayMetrics.densityDpi,
            )
        }
    }

    private fun showMessage(message: String) {
        scope.launch { snackbar.showSnackbar(message) }
    }
}

/** The manifest authority of the provider that shares `/sdcard/tekit/logs`. */
private const val MDM_ADMIN_LOGIN_ACTIVITY = Endpoints.MDM_ADMIN_PACKAGE + "/.ui.LoginActivity"
