package app.tekit.ui

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.tekit.R
import app.tekit.primary.NEEDS_DAEMON
import app.tekit.primary.apps.MainUserApps
import app.tekit.primary.apps.MainUserCatalogue
import app.tekit.primary.apps.OutsideUninstallFailure
import app.tekit.primary.apps.SystemApp
import app.tekit.primary.apps.isPackageUninstallUnconfirmed
import app.tekit.primary.apps.isSystemAppInstallUnconfirmed
import app.tekit.primary.apps.outsideUninstallFailure
import app.tekit.primary.mdm.OutsideRegistrationDeletionFailure
import app.tekit.primary.mdm.PrimaryCatalogue
import app.tekit.primary.mdm.outsideRegistrationDeletionFailure
import app.tekit.protocol.describe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class AppsTab { MINE, OUTSIDE, SYSTEM }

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
    fun failureMessage(resultUnconfirmed: Boolean): Int = if (resultUnconfirmed) unconfirmed else failed
}

/**
 * Owns the Apps tab, the daemon catalogue displayed there, and feedback for row actions.
 * The shared settings busy state coordinates mutations with the other settings pages.
 */
@Stable
internal class AppsUiState(
    private val mainUserApps: MainUserApps,
    private val primaryCatalogue: PrimaryCatalogue,
    private val readyDaemonGeneration: () -> Long?,
    private val context: Context,
    private val scope: CoroutineScope,
    settingsBusy: MutableState<Boolean>,
    private val showMessage: (String) -> Unit,
) {
    var busy by settingsBusy
        private set

    var tab by mutableStateOf(AppsTab.MINE)
        private set

    var readback by mutableStateOf<MainUserCatalogue?>(null)
        private set

    var loading by mutableStateOf(false)
        private set

    private var refreshError by mutableStateOf<String?>(null)
    val loadError: String? get() = readback?.catalogueFailure?.describe() ?: refreshError

    /** System packages with a row action in progress. */
    var busySystemPackages by mutableStateOf<Set<String>>(emptySet())
        private set

    /** Invalidates a catalogue read when a newer read starts or the daemon session changes. */
    private var loadGeneration = 0

    fun onDaemonSessionChanged(generation: Long?) {
        loadGeneration++
        readback = null
        loading = false
        refreshError = null
        busySystemPackages = emptySet()
        if (generation != null) loadCatalogue()
    }

    fun uninstallOutside(packageName: String) = runOutsideOperation(
        packageName,
        success = R.string.msg_outside_uninstall_done,
        failureMessage = { failure ->
            when (val result = outsideUninstallFailure(failure)) {
                is OutsideUninstallFailure.Failed ->
                    context.getString(R.string.msg_outside_uninstall_failed, result.detail)
                is OutsideUninstallFailure.Unconfirmed ->
                    context.getString(R.string.msg_outside_uninstall_unknown, result.detail)
                is OutsideUninstallFailure.RecordWriteFailed -> result.detail
            }
        },
    ) { mainUserApps.uninstallOutside(packageName) }

    fun deleteOutsideRegistration(packageName: String) = runOutsideOperation(
        packageName,
        success = R.string.msg_outside_delete_done,
        failureMessage = { failure ->
            when (val result = outsideRegistrationDeletionFailure(failure)) {
                is OutsideRegistrationDeletionFailure.Failed ->
                    context.getString(R.string.msg_outside_delete_failed, result.detail)
                is OutsideRegistrationDeletionFailure.Unconfirmed ->
                    context.getString(R.string.msg_outside_delete_unknown, result.detail)
                is OutsideRegistrationDeletionFailure.RecordWriteFailed -> result.detail
            }
        },
    ) { primaryCatalogue.deleteOutsideRegistration(packageName) }

    private fun runOutsideOperation(
        packageName: String,
        @StringRes success: Int,
        failureMessage: (Exception) -> String,
        operation: suspend () -> Unit,
    ) {
        if (readback?.catalogue == null || busy || busySystemPackages.isNotEmpty()) return
        busy = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { operation() }
                showMessage(context.getString(success, packageName))
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                showMessage(failureMessage(failure))
            } finally {
                busy = false
                loadCatalogue()
            }
        }
    }

    fun selectTab(tab: AppsTab) {
        if (this.tab == tab) return
        this.tab = tab
        // A read started by the daemon attach already covers this tab.
        if (tab != AppsTab.MINE && !loading) loadCatalogue()
    }

    /**
     * Reads the OEM catalogue and supplemental Outside Apps versions. Only the latest read in the
     * current daemon session can update the displayed state.
     */
    fun loadCatalogue() {
        val generation = ++loadGeneration
        readback = null
        loading = true
        refreshError = null
        // Start on the caller so the refresh pins the ready session for this request.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val loaded = mainUserApps.refreshCatalogue() ?: return@launch
                if (generation == loadGeneration) readback = loaded
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                if (generation == loadGeneration) {
                    refreshError = failure.describe()
                }
            } finally {
                if (generation == loadGeneration) loading = false
            }
        }
    }

    fun installSystemApp(app: SystemApp) = runSystemAppInstall(app, SystemAppOperation.INSTALL)

    fun updateSystemApp(app: SystemApp) = runSystemAppInstall(app, SystemAppOperation.UPDATE)

    private fun runSystemAppInstall(app: SystemApp, operation: SystemAppOperation) =
        runSystemAppOperation(app, operation, ::isSystemAppInstallUnconfirmed) { mainUserApps.installSystemApp(app) }

    fun uninstallSystemApp(app: SystemApp) =
        runSystemAppOperation(app, SystemAppOperation.UNINSTALL, ::isPackageUninstallUnconfirmed) {
            mainUserApps.uninstallSystemApp(app.row.packageName)
        }

    private fun runSystemAppOperation(
        app: SystemApp,
        operation: SystemAppOperation,
        isResultUnconfirmed: (Exception) -> Boolean,
        run: suspend () -> Unit,
    ) {
        val packageName = app.row.packageName
        if (readyDaemonGeneration() == null) {
            showMessage(NEEDS_DAEMON)
            return
        }
        if (readback?.catalogue == null || busy || packageName in busySystemPackages) return
        busy = true
        busySystemPackages = busySystemPackages + packageName
        scope.launch {
            try {
                withContext(Dispatchers.IO) { run() }
                showMessage(context.getString(operation.success, app.displayName()))
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                showMessage(
                    context.getString(
                        operation.failureMessage(isResultUnconfirmed(failure)),
                        app.displayName(),
                        failure.describe(),
                    ),
                )
            } finally {
                busySystemPackages = busySystemPackages - packageName
                busy = false
            }
            loadCatalogue()
        }
    }
}
