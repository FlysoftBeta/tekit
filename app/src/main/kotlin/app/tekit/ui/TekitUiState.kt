package app.tekit.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.tekit.ProductRuntime
import app.tekit.R
import app.tekit.catalog.SystemApp
import app.tekit.catalog.SystemApps
import app.tekit.logs.LogContentProvider
import app.tekit.logs.LogEvent
import app.tekit.logs.LogFilter
import app.tekit.logs.LogLines
import app.tekit.logs.LogView
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe
import app.tekit.vpn.LocalAdminController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The two lists of the Apps page. */
internal enum class AppsTab { MINE, SYSTEM }

/** Tabs, catalogue reads and UI-only actions for one console. */
@Stable
internal class TekitUiState(
    private val runtime: ProductRuntime,
    private val context: Context,
    private val scope: CoroutineScope,
    private val snackbar: SnackbarHostState,
) {
    var appsTab by mutableStateOf(AppsTab.MINE)
        private set

    var systemApps by mutableStateOf<List<SystemApp>>(emptyList())
        private set

    var systemLoading by mutableStateOf(false)
        private set

    var systemError by mutableStateOf<String?>(null)
        private set

    /** Invalidates a system-app read whose reply arrives after a newer one or a disconnect. */
    private var systemLoadGeneration = 0

    fun refresh() {
        runtime.refresh()
    }

    fun repairPermissions() {
        if (!runtime.repairPermissions()) {
            showMessage(context.getString(R.string.msg_daemon_not_connected))
        }
    }

    fun openSprdBatterySettings() {
        val intent = Intent().setClassName(
            "com.android.settings",
            "com.android.settings.Settings\$PowerUsageSummaryActivity",
        )
        try {
            context.startActivity(intent)
        } catch (failure: ActivityNotFoundException) {
            showMessage(context.getString(R.string.sprd_battery_settings_unavailable))
        } catch (failure: SecurityException) {
            showMessage(context.getString(R.string.sprd_battery_settings_unavailable))
        }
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
                withContext(Dispatchers.IO) { runtime.logs.captureNow() }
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
                withContext(Dispatchers.IO) { runtime.logs.clear() }
                showMessage(context.getString(R.string.msg_log_cleared))
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                showMessage(context.getString(R.string.msg_log_clear_failed, failure.describe()))
            }
        }
    }

    suspend fun logView(filter: LogFilter): LogView = runtime.logs.view(filter)

    fun logLines(): LogLines = runtime.logs.lines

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

    private fun showMessage(message: String) {
        scope.launch { snackbar.showSnackbar(message) }
    }
}

private const val MDM_ADMIN_LOGIN_ACTIVITY = Endpoints.MDM_ADMIN_PACKAGE + "/.ui.LoginActivity"
