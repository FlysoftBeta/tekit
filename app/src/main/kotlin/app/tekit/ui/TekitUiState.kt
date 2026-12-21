package app.tekit.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.tekit.R
import app.tekit.dock.canDrawDockOverlay
import app.tekit.logs.LogContentProvider
import app.tekit.logs.LogEvent
import app.tekit.logs.LogFilter
import app.tekit.primary.PrimaryRuntime
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe
import app.tekit.state.AppConfig
import app.tekit.state.DockOpenMode
import app.tekit.vpn.LocalAdminController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Owns the Settings UI holders, shared actions and the busy flag they coordinate through. */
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

    val apps = AppsUiState(
        mainUserApps = runtime.mainUserApps,
        primaryCatalogue = runtime.catalogue,
        readyDaemonGeneration = runtime::daemonGeneration,
        context = context,
        scope = scope,
        settingsBusy = settingsBusy,
        showMessage = ::showMessage,
    )
    val appListReview = AppListReviewState(
        appList = runtime.appList,
        readyDaemonGeneration = runtime::daemonGeneration,
        context = context,
        scope = scope,
        settingsBusy = settingsBusy,
        onApplied = apps::loadCatalogue,
    )
    val display = DisplayUiState(
        display = runtime.display,
        snapshot = runtime::snapshot,
        context = context,
        scope = scope,
        settingsBusy = settingsBusy,
        showMessage = ::showMessage,
    )
    val maintenance = MaintenanceUiState(
        runtime = runtime,
        context = context,
        scope = scope,
        settingsBusy = settingsBusy,
        showMessage = ::showMessage,
    )
    private val logs = runtime.logs

    fun onDaemonSessionChanged(generation: Long?) {
        appListReview.onDaemonSessionChanged()
        display.onDaemonSessionChanged(generation)
        apps.onDaemonSessionChanged(generation)
    }

    fun repairPermissions() {
        if (!runtime.repairPermissions()) {
            showMessage(context.getString(R.string.msg_daemon_not_connected))
        }
    }

    /**
     * Opens the OEM admin login through the daemon for a five-minute local-admin window.
     *
     * The login must be started by uid 1000 through Activity Manager, so a connected daemon is
     * required. The window opens first because the login's initial requests have to be answered
     * locally.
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
                withContext(Dispatchers.IO) { logs.captureLogNow() }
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
                withContext(Dispatchers.IO) { logs.clearLogs() }
                showMessage(context.getString(R.string.msg_log_cleared))
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                showMessage(context.getString(R.string.msg_log_clear_failed, failure.describe()))
            }
        }
    }

    fun setLogFilter(filter: LogFilter) {
        scope.launch {
            try {
                withContext(Dispatchers.IO) { logs.setLogFilter(filter) }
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

    fun setFindProcess(enabled: Boolean) {
        scope.launch {
            try {
                runtime.vpn.setFindProcess(enabled)
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                showMessage(failure.message ?: context.getString(R.string.msg_config_save_failed))
            }
        }
    }

    fun setDockOpenMode(mode: DockOpenMode) {
        if (busy) return
        if (mode == DockOpenMode.HOME) {
            if (runtime.companionSetup.operation.value != null) return
            if (!runtime.daemonReady) {
                showMessage(context.getString(R.string.msg_daemon_not_connected))
                return
            }
        }
        busy = true
        scope.launch {
            try {
                runtime.setDockOpenMode(mode)
                if (mode == DockOpenMode.OVERLAY && !canDrawDockOverlay(context)) {
                    openDockOverlaySettings()
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                showMessage(context.getString(R.string.dock_open_save_failed, failure.describe()))
            } finally {
                busy = false
            }
        }
    }

    fun openDockOverlaySettings() {
        val target = Uri.fromParts("package", context.packageName, null)
        try {
            context.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, target))
        } catch (failure: RuntimeException) {
            showMessage(context.getString(R.string.dock_open_overlay_settings_failed, failure.describe()))
        }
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

    private fun showMessage(message: String) {
        scope.launch { snackbar.showSnackbar(message) }
    }
}

private const val MDM_ADMIN_LOGIN_ACTIVITY = Endpoints.MDM_ADMIN_PACKAGE + "/.ui.LoginActivity"
