package app.tekit.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.annotation.StringRes
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import app.tekit.DensityPercent
import app.tekit.ProductRuntime
import app.tekit.R
import app.tekit.SystemApp
import app.tekit.SystemApps
import app.tekit.VolumeRequest
import app.tekit.logs.LogFilter
import app.tekit.logs.LogItem
import app.tekit.logs.LogKind
import app.tekit.logs.LogText
import app.tekit.protocol.AppListChangeKey
import app.tekit.protocol.AppListPlan
import app.tekit.protocol.Endpoints
import app.tekit.protocol.RpcException
import app.tekit.protocol.TeardownResult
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

/** The two mutually exclusive lists of the Apps page. */
internal enum class AppsTab { MINE, SYSTEM }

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
 * catalogue, the application-list review and the last teardown failure list.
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

    var teardownFailures by mutableStateOf<TeardownResult?>(null)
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
            // The persisted trial stays: a daemon killed mid-trial may have left the forced density
            // behind, and ProductRuntime settles the record on the next attach.
            trial = null
            systemLoadGeneration++
            systemApps = emptyList()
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

    fun refreshLogs() {
        runtime.refreshLogs()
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

    fun deleteLog(id: String) {
        scope.launch {
            try {
                withContext(Dispatchers.IO) { runtime.deleteLog(id) }
                showMessage(context.getString(R.string.msg_log_deleted))
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                showMessage(context.getString(R.string.msg_log_delete_failed, failure.describe()))
            }
        }
    }

    suspend fun readLog(item: LogItem, kind: LogKind, filter: LogFilter): LogText =
        runtime.readLog(item, kind, filter)

    /** Whether the entry's title, time or log text contains every one of [terms]. */
    suspend fun logMatches(item: LogItem, terms: List<String>): Boolean =
        runtime.logContains(
            id = item.id,
            label = "${logReasonLabel(context, item)}\n${logTimeLabel(item.startedAt)}",
            terms = terms,
        )

    /** Opens one log file as plain text in the app the user picks. */
    fun openLogExternally(item: LogItem, kind: LogKind) {
        scope.launch {
            val error = try {
                val file = runtime.logFile(item.id, kind)
                if (withContext(Dispatchers.IO) { file.isFile }) {
                    val uri = FileProvider.getUriForFile(context, LOG_FILE_AUTHORITY, file)
                    context.startActivity(
                        Intent(Intent.ACTION_VIEW)
                            .setDataAndType(uri, "text/plain")
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
                    )
                    null
                } else {
                    context.getString(R.string.msg_log_file_missing)
                }
            } catch (failure: ActivityNotFoundException) {
                context.getString(R.string.msg_log_no_viewer)
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                context.getString(R.string.msg_log_open_failed, failure.describe())
            }
            if (error != null) showMessage(error)
        }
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
                    // a process death; recovery needs it to undo a forced density it cannot see.
                    withContext(Dispatchers.IO) {
                        runtime.beginDisplayTrial(baseline, target, System.currentTimeMillis())
                    }
                    begun = true
                    val previous = withContext(Dispatchers.IO) { runtime.displayTry(target) }
                    next = DensityTrial(target, percent, previous)
                }
            } catch (failure: CancellationException) {
                if (begun) runtime.releaseDisplayTrial()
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
                // The daemon may still hold its own trial; keep the record for a later recovery.
                runtime.releaseDisplayTrial()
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
                // A missing daemon keeps the record; the runtime recovers it on the next attach.
                runtime.releaseDisplayTrial()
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

    /**
     * Follows the density a recovery pass settled on.
     *
     * Recovery runs while the screen may still show the density read on attach, so the label has to
     * move with the recovered value instead of keeping the stale trial percentage.
     */
    fun onDisplayRecovered(density: Int) {
        if (trial != null) return
        val baseline = densityBaseline ?: persistedBaseline() ?: return
        densityBaseline = baseline
        densityUnavailable = false
        densityPercent = DensityPercent.percentOf(baseline, density)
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

    fun installApk(uri: Uri) {
        if (busy) return
        if (!runtime.daemonConnected) {
            showMessage(ProductRuntime.NEEDS_DAEMON)
            return
        }
        busy = true
        scope.launch {
            var picked: File? = null
            try {
                picked = withContext(Dispatchers.IO) { copyPickedApk(uri, "picked") }
                val row = withContext(Dispatchers.IO) { runtime.installApk(picked) }
                showMessage(context.getString(R.string.msg_install_succeeded, row.name, row.packageName))
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                showMessage(context.getString(R.string.msg_install_failed, failure.describe()))
            } finally {
                picked?.delete()
                busy = false
            }
        }
    }

    fun uninstall(packageName: String) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { runtime.uninstall(packageName) }
                showMessage(context.getString(R.string.msg_uninstall_succeeded, packageName))
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                showMessage(context.getString(R.string.msg_uninstall_failed, failure.describe()))
            } finally {
                busy = false
            }
        }
    }

    fun selectAppsTab(tab: AppsTab) {
        if (appsTab == tab) return
        appsTab = tab
        // A read started by the daemon attach already covers this tab.
        if (tab == AppsTab.SYSTEM && !systemLoading) loadSystemApps()
    }

    /**
     * Reads the OEM catalogue through the daemon. A reply whose read was superseded by a newer read
     * or by a disconnect is dropped instead of replacing the current list.
     */
    fun loadSystemApps() {
        val generation = ++systemLoadGeneration
        if (!runtime.daemonConnected) {
            systemApps = emptyList()
            systemLoading = false
            systemError = null
            return
        }
        systemLoading = true
        systemError = null
        scope.launch {
            try {
                val apps = withContext(Dispatchers.IO) { SystemApps.list(runtime) }
                if (generation != systemLoadGeneration) return@launch
                systemApps = apps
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
                withContext(Dispatchers.IO) { SystemApps.install(context, runtime, app) }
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
     * file stays where it is: `SelfUpdate` extracts into the cache and asks for the following
     * volumes through [volumeRequest] when the stream crosses a volume boundary.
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

    fun teardown() {
        if (busy) return
        if (!runtime.daemonConnected) {
            showMessage(context.getString(R.string.msg_teardown_needs_daemon))
            return
        }
        busy = true
        scope.launch {
            var result: TeardownResult? = null
            try {
                result = withContext(Dispatchers.IO) { runtime.teardown() }
                if (result.failures.isEmpty()) {
                    // A successful teardown removes tekit itself; keep the UI locked until it does.
                    showMessage(context.getString(R.string.msg_teardown_running))
                } else {
                    teardownFailures = result
                    busy = false
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                showMessage(context.getString(R.string.msg_uninstall_failed, failure.describe()))
                busy = false
            }
        }
    }

    fun dismissTeardownFailures() {
        teardownFailures = null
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

    private fun copyPickedApk(uri: Uri, prefix: String): File {
        val target = File(context.cacheDir, "$prefix-${System.currentTimeMillis()}.apk")
        try {
            val input = context.contentResolver.openInputStream(uri)
                ?: throw IOException(context.getString(R.string.apk_open_failed, uri))
            input.use { source ->
                target.outputStream().use { output -> source.copyTo(output) }
            }
        } catch (failure: Exception) {
            target.delete()
            throw failure
        }
        return target
    }

    private fun showMessage(message: String) {
        scope.launch { snackbar.showSnackbar(message) }
    }
}

/** The manifest authority of the provider that shares `/sdcard/tekit/logs`. */
private const val LOG_FILE_AUTHORITY = "app.tekit.logs"
private const val MDM_ADMIN_LOGIN_ACTIVITY = Endpoints.MDM_ADMIN_PACKAGE + "/.ui.LoginActivity"
