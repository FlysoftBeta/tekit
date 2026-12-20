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
import app.tekit.primary.AppliedDisplayTrial
import app.tekit.primary.DisplayBaseline
import app.tekit.primary.DisplayTrialCleanupException
import app.tekit.primary.PrimaryRuntime
import app.tekit.R
import app.tekit.primary.update.VolumeRequest
import app.tekit.logs.LogContentProvider
import app.tekit.logs.LogEvent
import app.tekit.logs.LogFilter
import app.tekit.logs.LogLines
import app.tekit.logs.LogView
import app.tekit.protocol.Endpoints
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import app.tekit.state.AppConfig
import app.tekit.vpn.LocalAdminController
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnState
import java.io.File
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

/**
 * Owns shared settings actions and the transient state of the device and maintenance pages.
 * The Apps page and the application-list review share the settings busy flag.
 */
@Stable
internal class TekitUiState(
    private val runtime: PrimaryRuntime,
    private val context: Context,
    private val scope: CoroutineScope,
    private val snackbar: SnackbarHostState,
) {
    private val settingsBusy = mutableStateOf(false)

    var busy by settingsBusy
        private set

    val apps = AppsUiState(runtime, context, scope, settingsBusy, ::showMessage)
    val appListReview = AppListReviewState(runtime, context, scope, settingsBusy, apps::loadCatalogue)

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

    fun onDaemonSessionChanged(generation: Long?) {
        appListReview.onDaemonSessionChanged()
        densityGeneration = generation
        densityBaseline = null
        densityPercent = null
        densityUnavailable = false
        trial = null
        if (generation != null) loadDensityBaseline(generation)
        apps.onDaemonSessionChanged(generation)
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
                    showMessage(runtime.lastError ?: PrimaryRuntime.NEEDS_DAEMON)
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

    /**
     * Installs the update package [file] (a whole `*.tar.zst` or its first volume). The selected
     * file stays where it is: `SelfUpdate` reads it in place and asks for the following volumes
     * through [volumeRequest] when the stream crosses a volume boundary.
     */
    fun updatePackage(file: File) {
        if (busy) return
        if (!runtime.daemonReady) {
            showMessage(PrimaryRuntime.NEEDS_DAEMON)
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
