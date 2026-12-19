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
import app.tekit.DensityPercent
import app.tekit.ProductRuntime
import app.tekit.R
import app.tekit.SystemApp
import app.tekit.SystemApps
import app.tekit.systemAppsOf
import app.tekit.VolumeRequest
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One open density trial: the applied dpi and what the daemon restores on cancel. */
internal data class DensityTrial(
    val targetDensity: Int,
    val percent: Int,
    val previousDensity: Int,
)

internal enum class AppsTab { MINE, OUTSIDE, SYSTEM }

/** The OEM application-list update, from the fetch to the applied result. */
internal sealed interface AppListUpdateState {
    data object Idle : AppListUpdateState

    /** Fetching the OEM list and asking the daemon for a plan. */
    data object Planning : AppListUpdateState

    /** The planned changes wait for the user; [blocklistError] is the last blocklist save failure. */
    data class Review(val plan: AppListPlan, val blocklistError: String? = null) : AppListUpdateState

    /** Writing the selected changes; nothing is left to review. */
    data object Applying : AppListUpdateState

    data class Done(val message: String) : AppListUpdateState

    data class Failed(val message: String) : AppListUpdateState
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

    var systemApps by mutableStateOf<List<SystemApp>>(emptyList())
        private set

    var outsideCatalogue by mutableStateOf<MdmApps?>(null)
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

    var densityBaseline by mutableStateOf<Int?>(null)
        private set

    var densityUnavailable by mutableStateOf(false)
        private set

    var densityLoading by mutableStateOf(false)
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

    fun onDaemonConnectionChanged(connected: Boolean) {
        if (!connected) {
            densityBaseline = null
            densityPercent = null
            densityUnavailable = false
            densityLoading = false
            // The persisted trial stays in the state file; the next explicit density operation
            // owns its confirm or cancel record.
            trial = null
            systemLoadGeneration++
            systemApps = emptyList()
            outsideCatalogue = null
            systemLoading = false
            systemError = null
            systemBusy = emptySet()
        } else {
            if (densityBaseline == null && !densityLoading) {
                loadDensityBaseline()
            }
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
        if (!runtime.daemonConnected) {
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
        if (busy || trial != null || !runtime.daemonConnected) return
        busy = true
        scope.launch {
            var error: String? = null
            var next: DensityTrial? = null
            var measured: Int? = null
            var begun = false
            try {
                val baseline = persistedBaseline() ?: withContext(Dispatchers.IO) {
                    runtime.displayBaseline()
                }
                measured = baseline
                if (baseline == null) {
                    error = runtime.lastError ?: ProductRuntime.NEEDS_DAEMON
                } else {
                    val percent = densityPercent ?: DensityPercent.percentOf(
                        baseline,
                        context.resources.displayMetrics.densityDpi,
                    )
                    val target = DensityPercent.targetDensity(baseline, percent)
                    // The record is written before the daemon call so it survives a lost reply or
                    // a process death.
                    withContext(Dispatchers.IO) {
                        runtime.beginDisplayTrial(baseline, target, System.currentTimeMillis())
                    }
                    begun = true
                    val previous = withContext(Dispatchers.IO) { runtime.displayTry(target) }
                    next = DensityTrial(target, percent, previous)
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                var message = failure.message ?: context.getString(R.string.msg_density_failed)
                if (begun) {
                    clearTrialRecord()?.let {
                        message = context.getString(R.string.msg_density_clear_failed, message, it)
                    }
                }
                error = message
            } finally {
                busy = false
            }
            if (measured != null) {
                densityBaseline = measured
                densityUnavailable = false
            } else {
                densityUnavailable = true
            }
            if (next != null) {
                densityPercent = next.percent
                trial = next
            }
            error?.let(::showMessage)
        }
    }

    fun confirmTrial(trial: DensityTrial) {
        if (this.trial !== trial) return
        this.trial = null
        scope.launch {
            try {
                withContext(Dispatchers.IO) { runtime.displayConfirm() }
                withContext(Dispatchers.IO) { runtime.confirmDisplayTrial(trial.targetDensity) }
                densityPercent = trial.percent
                showMessage(context.getString(R.string.msg_density_confirmed))
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                // The daemon may still hold its own trial; keep the record.
                restoreDensity(trial.previousDensity)
                showMessage(failure.message ?: context.getString(R.string.msg_density_confirm_failed))
            }
        }
    }

    fun cancelTrial(trial: DensityTrial) {
        if (this.trial !== trial) return
        this.trial = null
        scope.launch {
            try {
                withContext(Dispatchers.IO) { runtime.displayCancel() }
                withContext(Dispatchers.IO) { runtime.clearDisplayTrial() }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                // A missing daemon keeps the record.
                showMessage(failure.message ?: context.getString(R.string.msg_density_cancel_failed))
            } finally {
                restoreDensity(trial.previousDensity)
            }
        }
    }

    /** Called when the activity is destroyed with a trial still open. */
    fun cancelTrialOnExit() {
        if (trial == null) return
        trial = null
        runtime.cancelDisplayTrial()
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
        if (busy || systemBusy.isNotEmpty()) return
        busy = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { operation() }
                showMessage(context.getString(success, packageName))
            } catch (failure: CancellationException) {
                throw failure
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
        if (!runtime.daemonConnected) {
            systemApps = emptyList()
            outsideCatalogue = null
            systemLoading = false
            systemError = null
            return
        }
        systemLoading = true
        systemError = null
        scope.launch {
            try {
                val catalogue = withContext(Dispatchers.IO) { runtime.daemonClient.call(Methods.MdmApps, Unit) }
                if (generation != systemLoadGeneration) return@launch
                outsideCatalogue = catalogue
                systemApps = systemAppsOf(catalogue, runtime.state)
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                if (generation == systemLoadGeneration) {
                    outsideCatalogue = null
                    systemError = failure.describe()
                }
            } finally {
                if (generation == systemLoadGeneration) systemLoading = false
            }
        }
    }

    fun installSystemApp(app: SystemApp) {
        runSystemAppInstall(app, R.string.msg_system_app_installed)
    }

    fun updateSystemApp(app: SystemApp) {
        runSystemAppInstall(app, R.string.msg_system_app_updated)
    }

    /** Downloads, validates and installs one system app; [successRes] says install or update. */
    private fun runSystemAppInstall(app: SystemApp, @StringRes successRes: Int) {
        val packageName = app.row.packageName
        if (!runtime.daemonConnected) {
            showMessage(ProductRuntime.NEEDS_DAEMON)
            return
        }
        if (busy || packageName in systemBusy) return
        busy = true
        systemBusy = systemBusy + packageName
        scope.launch {
            try {
                withContext(Dispatchers.IO) { SystemApps.install(runtime, app) }
                showMessage(context.getString(successRes, app.displayName()))
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                showMessage(
                    context.getString(
                        R.string.msg_system_app_install_failed,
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

    /** Removes the package but keeps the catalogue row, so the app stays listed as not installed. */
    fun uninstallSystemApp(app: SystemApp) {
        val packageName = app.row.packageName
        if (!runtime.daemonConnected) {
            showMessage(ProductRuntime.NEEDS_DAEMON)
            return
        }
        if (busy || packageName in systemBusy) return
        busy = true
        systemBusy = systemBusy + packageName
        scope.launch {
            try {
                withContext(Dispatchers.IO) { SystemApps.uninstall(runtime, packageName) }
                showMessage(context.getString(R.string.msg_system_app_uninstalled, app.displayName()))
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                showMessage(
                    context.getString(
                        R.string.msg_system_app_uninstall_failed,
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
        if (!runtime.daemonConnected) {
            appListUpdate = AppListUpdateState.Failed(
                context.getString(R.string.apps_update_list_daemon_required),
            )
            return
        }
        if (appListUpdate is AppListUpdateState.Review ||
            appListUpdate == AppListUpdateState.Planning ||
            appListUpdate == AppListUpdateState.Applying
        ) {
            return
        }
        appListUpdate = AppListUpdateState.Planning
        scope.launch {
            try {
                val plan = withContext(Dispatchers.IO) { runtime.appListPlan() }
                if (plan.entries.isEmpty()) {
                    applyAppListPlan(plan, emptyList())
                } else {
                    appListUpdate = AppListUpdateState.Review(plan)
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                appListUpdate = AppListUpdateState.Failed(
                    context.getString(R.string.apps_update_list_failed, failure.describe()),
                )
            }
        }
    }

    /** Saves [packages] as the blocklist; a failure stays inside the open review. */
    fun saveAppListBlocklist(packages: Set<String>) {
        if (appListUpdate !is AppListUpdateState.Review) return
        scope.launch {
            val error = try {
                withContext(Dispatchers.IO) { runtime.updateAppListBlocklist(packages) }
                null
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                context.getString(R.string.apps_update_list_blocklist_failed, failure.describe())
            }
            val review = appListUpdate as? AppListUpdateState.Review ?: return@launch
            appListUpdate = review.copy(blocklistError = error)
        }
    }

    fun applyAppList(selected: Set<AppListChangeKey>) {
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

    fun dismissAppListUpdate() {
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
        if (!runtime.daemonConnected) {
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
        if (!runtime.daemonConnected) {
            showMessage(context.getString(R.string.msg_daemon_not_connected))
            return
        }
        busy = true
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { runtime.removeCompanion() }
                if (result.failures.isEmpty()) {
                    busy = false
                    showMessage(
                        runtime.lastCompanionRemoveMessage
                            ?: RemovalAction.REMOVE_COMPANION.runningMessage,
                    )
                } else {
                    removalFailure = RemovalFailure.CompanionRemove(result)
                    busy = false
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                busy = false
                showMessage(
                    "${RemovalAction.REMOVE_COMPANION.title} 失败：${failure.describe()}",
                )
            }
        }
    }

    /**
     * Records the setup intent PENDING and drives the handshake whose policy push and permission
     * read request `companion.setup` through the runtime. The Maintenance page offers this for every
     * recorded intent: PENDING retries, REMOVED restores, and DONE repairs a main placement that was
     * removed outside the product without automatically creating it.
     */
    fun retryCompanionSetup() {
        if (busy) return
        if (!runtime.daemonConnected) {
            showMessage(context.getString(R.string.msg_daemon_not_connected))
            return
        }
        busy = true
        scope.launch {
            try {
                val started = withContext(Dispatchers.IO) { runtime.retryCompanionSetup() }
                showMessage(
                    if (started) {
                        "已发起主侧 Companion 设置"
                    } else {
                        runtime.lastError ?: "无法发起主侧 Companion 设置"
                    },
                )
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                showMessage("重试主侧 Companion 设置失败：${failure.describe()}")
            } finally {
                busy = false
            }
        }
    }

    /** Deletes the current managed profile, which also removes this App. */
    fun deleteManagedProfile() {
        if (busy) return
        if (!runtime.daemonConnected) {
            showMessage(context.getString(R.string.msg_daemon_not_connected))
            return
        }
        busy = true
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { runtime.deleteManagedProfile() }
                if (result.failures.isEmpty()) {
                    // The profile deletion removes this App; keep the UI locked until it does.
                    showMessage(
                        runtime.lastManagedProfileDeleteMessage
                            ?: RemovalAction.DELETE_MANAGED_PROFILE.runningMessage,
                    )
                } else {
                    removalFailure = RemovalFailure.ManagedProfileDelete(result)
                    busy = false
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                busy = false
                showMessage(
                    "${RemovalAction.DELETE_MANAGED_PROFILE.title} 失败：${failure.describe()}",
                )
            }
        }
    }

    fun dismissRemovalFailure() {
        removalFailure = null
    }

    private fun restoreDensity(previous: Int) {
        densityBaseline?.let { baseline ->
            densityPercent = DensityPercent.percentOf(baseline, previous)
        }
    }

    /** The baseline recorded with an earlier trial; the daemon only measures it once. */
    private fun persistedBaseline(): Int? = runtime.state.display.baseDensity

    /** Clears the record after a refused trial; returns the failure description, if any. */
    private suspend fun clearTrialRecord(): String? =
        try {
            withContext(Dispatchers.IO) { runtime.clearDisplayTrial() }
            null
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            failure.describe()
        }

    private fun loadDensityBaseline() {
        densityLoading = true
        scope.launch {
            val baseline = persistedBaseline() ?: try {
                withContext(Dispatchers.IO) { runtime.displayBaseline() }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                null
            }
            densityLoading = false
            if (baseline == null) {
                densityUnavailable = true
            } else {
                densityBaseline = baseline
                densityUnavailable = false
                if (densityPercent == null) {
                    densityPercent = DensityPercent.percentOf(
                        baseline,
                        context.resources.displayMetrics.densityDpi,
                    )
                }
            }
        }
    }

    private fun showMessage(message: String) {
        scope.launch { snackbar.showSnackbar(message) }
    }
}

/** The manifest authority of the provider that shares `/sdcard/tekit/logs`. */
private const val MDM_ADMIN_LOGIN_ACTIVITY = Endpoints.MDM_ADMIN_PACKAGE + "/.ui.LoginActivity"
