package app.tekit

import android.app.Application
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.annotation.StringRes
import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.tekit.protocol.AppListChangeKey
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcError
import app.tekit.protocol.RpcException
import app.tekit.vpn.PendingInstalls
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** One app tekit installed, as PackageManager reports it now. */
internal data class AppItem(
    val packageName: String,
    val name: String,
    val versionName: String?,
    val versionCode: Long,
    val icon: ImageBitmap?,
)

internal sealed interface AppListUpdateState {
    data object Idle : AppListUpdateState

    /** Fetching the server list and uploading it for a plan. */
    data object Planning : AppListUpdateState

    /**
     * Waiting for the user to pick the changes. [blocklist] is the saved blocklist; [blocklistError]
     * is set when the last attempt to save it failed.
     */
    data class Review(
        val review: AppListReview,
        val blocklist: List<String>,
        val blocklistError: RpcError? = null,
    ) : AppListUpdateState

    data object Applying : AppListUpdateState

    data class Done(val message: String) : AppListUpdateState

    data class Failed(val error: RpcError) : AppListUpdateState
}

internal val AppListUpdateState.running: Boolean
    get() = this == AppListUpdateState.Planning ||
        this == AppListUpdateState.Applying ||
        this is AppListUpdateState.Review

/** The installed version a local install would replace. */
internal data class InstalledVersion(val versionName: String, val versionCode: Long)

/** A local APK or bundle on its way from the file picker to PackageManager. */
internal sealed interface LocalInstallState {
    data object Idle : LocalInstallState

    /** Copying and unpacking the picked file. */
    data object Staging : LocalInstallState

    /** Waiting for the user to confirm and pick the splits. */
    data class Confirm(val apk: LocalApk, val installed: InstalledVersion?) : LocalInstallState

    data class Installing(val apk: LocalApk, val installed: InstalledVersion?) : LocalInstallState
}

internal data class AppListUiState(
    val items: List<AppItem> = emptyList(),
    val busy: Set<String> = emptySet(),
    val managedError: RpcError? = null,
    val action: ActionState = ActionState.Idle,
    val update: AppListUpdateState = AppListUpdateState.Idle,
    val local: LocalInstallState = LocalInstallState.Idle,
)

/**
 * The apps tekit installed (`AppState.managedApps`), local APK installs, uninstalls and the OEM
 * application-list sync. The list follows the App state and PackageManager by itself: it is rebuilt
 * whenever the managed set changes and whenever the screen resumes.
 */
internal class AppListViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application
    private val repository = ProductRepository(application)
    private val network = NetworkRepository(application)
    private val localApks = LocalApkStager(application)
    private val mutableState = MutableStateFlow(AppListUiState())
    val state: StateFlow<AppListUiState> = mutableState.asStateFlow()

    private val reloadMutex = Mutex()
    private var installed: Map<String, AppItem> = emptyMap()
    private var managed: Set<String> = emptySet()

    init {
        viewModelScope.launch {
            ProductRuntime.state
                .map { it?.managedApps.orEmpty().toSet() }
                .distinctUntilChanged()
                .collect { reload() }
        }
    }

    /** Re-reads PackageManager; apps can be removed outside tekit while the App is in the background. */
    fun reload() {
        viewModelScope.launch {
            reloadLocalState()
            mutableState.update { it.copy(items = sortedItems()) }
        }
    }

    fun installLocalApk(file: File) {
        prepareLocal { localApks.stage(file) }
    }

    fun installLocalApk(uri: Uri) {
        prepareLocal { localApks.stage(uri) }
    }

    /** Stages the picked file and opens the confirmation; nothing is installed yet. */
    private fun prepareLocal(stage: () -> LocalApk) {
        if (mutableState.value.local != LocalInstallState.Idle) return
        if (!SystemdConnection.state.value.connected) {
            val error = RpcException(ErrorCode.UNAVAILABLE, app.getString(R.string.apps_local_daemon_required))
            mutableState.update { it.copy(action = ActionState.Failed(error.toError())) }
            return
        }
        mutableState.update { it.copy(local = LocalInstallState.Staging, action = ActionState.Idle) }
        viewModelScope.launch {
            val next = try {
                val apk = withContext(Dispatchers.IO) { stage() }
                LocalInstallState.Confirm(apk, withContext(Dispatchers.IO) { installedVersion(apk.packageName) })
            } catch (failure: RpcException) {
                mutableState.update { it.copy(action = ActionState.Failed(failure.toError())) }
                LocalInstallState.Idle
            }
            mutableState.update { it.copy(local = next) }
        }
    }

    fun cancelLocalInstall() {
        val confirm = mutableState.value.local as? LocalInstallState.Confirm ?: return
        mutableState.update { it.copy(local = LocalInstallState.Idle) }
        viewModelScope.launch(Dispatchers.IO) { localApks.discard(confirm.apk) }
    }

    /** Installs the confirmed package with [splits], then deletes the staged files. */
    fun confirmLocalInstall(splits: List<LocalSplit>) {
        val confirm = mutableState.value.local as? LocalInstallState.Confirm ?: return
        val apk = confirm.apk
        mutableState.update {
            it.copy(local = LocalInstallState.Installing(apk, confirm.installed), action = ActionState.Running)
        }
        viewModelScope.launch {
            var busy: String? = null
            val result = try {
                if (apk.packageName in mutableState.value.busy) {
                    throw RpcException(ErrorCode.UNAVAILABLE, app.getString(R.string.apps_local_busy, apk.name))
                }
                busy = apk.packageName
                mutableState.update { it.copy(busy = it.busy + apk.packageName) }
                val previous = installed[apk.packageName]?.takeIf { apk.packageName in managed }
                ProductRuntime.addMdmScope(apk.packageName)
                PendingInstalls.add(apk.packageName)
                try {
                    repository.install(apk, splits, previous?.name)
                    addManaged(apk.packageName)
                } finally {
                    PendingInstalls.remove(apk.packageName)
                }
                ActionState.Succeeded(
                    app.getString(
                        if (confirm.installed == null) R.string.apps_installed else R.string.apps_updated,
                        previous?.name ?: apk.name,
                    ),
                )
            } catch (failure: RpcException) {
                ActionState.Failed(failure.toError())
            } finally {
                busy?.let { packageName -> mutableState.update { it.copy(busy = it.busy - packageName) } }
                withContext(Dispatchers.IO) { localApks.discard(apk) }
            }
            mutableState.update { it.copy(action = result, local = LocalInstallState.Idle) }
            reload()
        }
    }

    /** The version of [packageName] installed now, whether or not tekit manages it. */
    private fun installedVersion(packageName: String): InstalledVersion? = try {
        val info = packageInfo(app.packageManager, packageName)
        InstalledVersion(info.versionName?.takeIf { it.isNotBlank() } ?: info.longVersionCode.toString(), info.longVersionCode)
    } catch (failure: PackageManager.NameNotFoundException) {
        null
    }

    override fun onCleared() {
        (mutableState.value.local as? LocalInstallState.Confirm)?.let { localApks.discard(it.apk) }
    }

    fun uninstall(item: AppItem) {
        if (item.packageName in mutableState.value.busy) return
        if (!SystemdConnection.state.value.connected) return
        mutableState.update {
            it.copy(busy = it.busy + item.packageName, action = ActionState.Running)
        }
        viewModelScope.launch {
            val result = try {
                repository.remove(item.packageName)
                removeManaged(item.packageName)
                ProductRuntime.removeMdmScope(item.packageName)
                ActionState.Succeeded(app.getString(R.string.apps_uninstalled, item.name))
            } catch (failure: RpcException) {
                ActionState.Failed(failure.toError())
            } finally {
                mutableState.update { it.copy(busy = it.busy - item.packageName) }
            }
            mutableState.update { it.copy(action = result) }
            reload()
        }
    }

    /** The "更新系统应用" action: uploads the server list and shows the planned changes. */
    fun updateAppList() {
        if (mutableState.value.update.running) return
        if (!SystemdConnection.state.value.connected) {
            failUpdate(ErrorCode.UNAVAILABLE, R.string.apps_update_list_daemon_required)
            return
        }
        val appState = ProductRuntime.state.value
        if (appState == null) {
            failUpdate(ErrorCode.UNAVAILABLE, R.string.apps_update_list_state_unavailable)
            return
        }
        mutableState.update { it.copy(update = AppListUpdateState.Planning) }
        viewModelScope.launch {
            val review = try {
                network.planAppList((appState.managedApps + appState.mdmScope).distinct())
            } catch (failure: RpcException) {
                mutableState.update { it.copy(update = AppListUpdateState.Failed(failure.toError())) }
                return@launch
            }
            if (review.plan.entries.isEmpty()) {
                apply(emptyList())
            } else {
                val blocklist = ProductRuntime.state.value?.appListBlocklist.orEmpty()
                mutableState.update { it.copy(update = AppListUpdateState.Review(review, blocklist)) }
            }
        }
    }

    /** Saves [packages] as the blocklist while the review stays open. */
    fun saveAppListBlocklist(packages: Set<String>) {
        if (mutableState.value.update !is AppListUpdateState.Review) return
        viewModelScope.launch {
            val result = try {
                ProductRuntime.updateAppListBlocklist(packages)
                null
            } catch (failure: RpcException) {
                RpcError(failure.code, app.getString(R.string.apps_update_list_blocklist_failed, failure.message))
            }
            mutableState.update { state ->
                val review = state.update as? AppListUpdateState.Review ?: return@update state
                val saved = ProductRuntime.state.value?.appListBlocklist.orEmpty()
                state.copy(update = review.copy(blocklist = saved, blocklistError = result))
            }
        }
    }

    /** Applies the [selected] plan entries. */
    fun confirmAppList(selected: Set<AppListChangeKey>) {
        if (mutableState.value.update !is AppListUpdateState.Review) return
        viewModelScope.launch { apply(selected.toList()) }
    }

    /** Closes the review without writing; teksystemd drops the plan on the next upload. */
    fun dismissAppList() {
        if (mutableState.value.update !is AppListUpdateState.Review) return
        mutableState.update {
            it.copy(update = AppListUpdateState.Done(app.getString(R.string.apps_update_list_cancelled)))
        }
    }

    /** Hides the last outcome message of an install, uninstall or list sync. */
    fun dismissMessages() {
        mutableState.update { state ->
            state.copy(
                action = if (state.action == ActionState.Running) state.action else ActionState.Idle,
                update = if (state.update.running) state.update else AppListUpdateState.Idle,
            )
        }
    }

    private suspend fun apply(selected: List<AppListChangeKey>) {
        mutableState.update { it.copy(update = AppListUpdateState.Applying) }
        val update = try {
            val result = network.applyAppList(selected)
            AppListUpdateState.Done(
                app.getString(
                    R.string.apps_update_list_synced,
                    result.inserted,
                    result.updated,
                    result.deleted,
                ),
            )
        } catch (failure: RpcException) {
            AppListUpdateState.Failed(failure.toError())
        }
        mutableState.update { it.copy(update = update) }
    }

    private fun failUpdate(code: ErrorCode, @StringRes message: Int) {
        val error = RpcException(code, app.getString(message)).toError()
        mutableState.update { it.copy(update = AppListUpdateState.Failed(error)) }
    }

    private suspend fun reloadLocalState() = reloadMutex.withLock {
        mutableState.update { it.copy(managedError = null) }
        managed = ProductRuntime.state.value?.managedApps.orEmpty().toSet()
        val scan = scanInstalled(managed)
        installed = scan.installed
        if (scan.absent.isNotEmpty()) {
            val remaining = managed - scan.absent
            try {
                ProductRuntime.updateManagedApps(remaining.toList())
                managed = remaining
            } catch (failure: RpcException) {
                val error = RpcError(failure.code, app.getString(R.string.apps_managed_write_failed, failure.message))
                mutableState.update { it.copy(managedError = error) }
            }
        }
    }

    private suspend fun addManaged(packageName: String) {
        val updated = managed + packageName
        ProductRuntime.updateManagedApps(updated.toList())
        managed = updated
    }

    private suspend fun removeManaged(packageName: String) {
        val updated = managed - packageName
        ProductRuntime.updateManagedApps(updated.toList())
        managed = updated
    }

    private data class InstalledScan(
        val installed: Map<String, AppItem>,
        /** Packages PackageManager definitively reports as not installed. */
        val absent: Set<String>,
    )

    /**
     * Queries PackageManager only for packages tekit manages, so other installed apps never reach
     * the list. A package that vanished through another entry point is reported as absent so the
     * caller can drop its record.
     */
    private suspend fun scanInstalled(packages: Set<String>): InstalledScan = withContext(Dispatchers.IO) {
        val packageManager = app.packageManager
        val found = LinkedHashMap<String, AppItem>()
        val absent = linkedSetOf<String>()
        val busy = mutableState.value.busy
        for (packageName in packages) {
            val previous = installed[packageName]
            if (packageName in busy) {
                if (previous != null) found[packageName] = previous
                continue
            }
            val info = try {
                packageInfo(packageManager, packageName)
            } catch (failure: PackageManager.NameNotFoundException) {
                absent += packageName
                continue
            } catch (failure: RuntimeException) {
                Log.w(TAG, "Could not read $packageName from PackageManager", failure)
                previous?.let { found[packageName] = it }
                continue
            }
            info.toItem(packageManager)?.let { found[packageName] = it }
        }
        InstalledScan(found, absent)
    }

    private fun packageInfo(packageManager: PackageManager, packageName: String): PackageInfo =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0)
        }

    private fun PackageInfo.toItem(packageManager: PackageManager): AppItem? {
        val application = applicationInfo ?: return null
        val label = try {
            packageManager.getApplicationLabel(application).toString().takeIf { it.isNotBlank() }
        } catch (failure: RuntimeException) {
            null
        } ?: packageName
        val icon = try {
            packageManager.getApplicationIcon(application).toImageBitmap()
        } catch (failure: RuntimeException) {
            null
        }
        return AppItem(
            packageName = packageName,
            name = label,
            versionName = versionName,
            versionCode = longVersionCode,
            icon = icon,
        )
    }

    private fun sortedItems(): List<AppItem> = installed.values
        .filter { it.packageName in managed && it.packageName != Endpoints.APP_PACKAGE }
        .sortedWith(compareBy({ it.name.lowercase() }, { it.packageName }))

    private companion object {
        const val TAG = "AppList"
    }
}
