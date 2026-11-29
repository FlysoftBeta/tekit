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
import app.tekit.protocol.AppConfig
import app.tekit.protocol.AppListChangeKey
import app.tekit.protocol.CatalogApp
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmApp
import app.tekit.protocol.RpcError
import app.tekit.protocol.RpcException
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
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

internal data class InstalledApp(
    val versionCode: Long,
    val versionName: String?,
    val label: String,
    val icon: ImageBitmap?,
)

/** An APK the App could install: a highest-version catalog entry or a locally imported APK. */
internal data class AvailableApp(
    val appId: Int,
    val name: String,
    val packageName: String,
    val versionCode: Int,
    val versionName: String,
    val size: Long,
    val md5: String,
    val signature: String,
    val rating: Int,
    val downloadUrl: String?,
    val local: Boolean,
    val icon: ImageBitmap? = null,
) {
    fun toMdmApp(displayName: String?): MdmApp = MdmApp(
        appId = appId,
        name = displayName?.takeIf { it.isNotBlank() } ?: name,
        packageName = packageName,
        downloadUrl = downloadUrl ?: Endpoints.downloadUrl(md5),
        versionCode = versionCode,
        versionName = versionName,
        size = size,
        rating = rating,
        signature = signature,
        md5 = md5,
    )

    companion object {
        fun fromCatalog(app: CatalogApp): AvailableApp? {
            if (app.md5.isBlank() || app.signature.isBlank() || app.packageName.isBlank()) return null
            return AvailableApp(
                appId = app.appId,
                name = app.name.ifBlank { app.packageName },
                packageName = app.packageName,
                versionCode = app.versionCode,
                versionName = app.versionName,
                size = app.size,
                md5 = app.md5,
                signature = app.signature,
                rating = app.rating,
                downloadUrl = app.apkUrl ?: Endpoints.downloadUrl(app.md5),
                local = false,
            )
        }

        fun fromLocal(apk: LocalApk): AvailableApp? {
            val signature = apk.signature ?: return null
            return AvailableApp(
                appId = 0,
                name = apk.name,
                packageName = apk.packageName,
                versionCode = apk.versionCode,
                versionName = apk.versionName,
                size = apk.size,
                md5 = apk.md5,
                signature = signature,
                rating = 0,
                downloadUrl = null,
                local = true,
                icon = apk.icon,
            )
        }
    }
}

internal enum class AppAction { INSTALL, UPDATE, UNINSTALL }

/** One row of the mixed Apps screen: a catalog/local offer and/or a tekit-managed installation. */
internal data class AppItem(
    val packageName: String,
    val name: String,
    val installed: InstalledApp?,
    val available: AvailableApp?,
    val managed: Boolean,
    val icon: ImageBitmap? = null,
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

internal data class AppListUiState(
    val config: AppConfig? = null,
    val items: List<AppItem> = emptyList(),
    val busy: Set<String> = emptySet(),
    val loading: Boolean = false,
    val catalogError: RpcError? = null,
    val managedError: RpcError? = null,
    val action: ActionState = ActionState.Idle,
    val update: AppListUpdateState = AppListUpdateState.Idle,
) {
    /**
     * INSTALL for a source that is not installed by tekit. An installed app always offers
     * UNINSTALL; UPDATE is an extra choice when some source has a higher version code.
     */
    fun actionsFor(item: AppItem): List<AppAction> {
        val available = item.available
        if (!item.managed) {
            return if (available != null) listOf(AppAction.INSTALL) else emptyList()
        }
        val installed = item.installed
            ?: return if (available != null) listOf(AppAction.INSTALL) else emptyList()
        if (available != null && installed.versionCode < available.versionCode.toLong()) {
            return listOf(AppAction.UPDATE, AppAction.UNINSTALL)
        }
        return listOf(AppAction.UNINSTALL)
    }
}

internal class AppListViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application
    private val repository = ProductRepository(application)
    private val network = NetworkRepository(application)
    private val localCatalog = LocalCatalog(application)
    private val mutableState = MutableStateFlow(AppListUiState())
    val state: StateFlow<AppListUiState> = mutableState.asStateFlow()

    private val reloadMutex = Mutex()
    private var remote: Map<String, CatalogApp> = emptyMap()
    private var local: Map<String, LocalApk> = emptyMap()
    private var installed: Map<String, InstalledApp> = emptyMap()
    private var managed: Set<String> = emptySet()
    private var refreshPending = false

    init {
        refreshLocal()
        viewModelScope.launch {
            ProductRuntime.state.collect { state ->
                val previousConfig = mutableState.value.config
                mutableState.update { it.copy(config = state?.config) }
                if (previousConfig != state?.config) {
                    refresh()
                } else if (state?.managedApps.orEmpty().toSet() != managed) {
                    refreshLocal()
                }
            }
        }
        viewModelScope.launch {
            SystemdConnection.state
                .map { it.connection is Connection.Connected }
                .distinctUntilChanged()
                .collect { connected ->
                    if (connected) refresh()
                }
        }
    }

    /** Reloads the catalogs and the local state (managed apps, installed packages, imported APKs). */
    fun refresh() {
        if (mutableState.value.loading) {
            refreshPending = true
            return
        }
        mutableState.update { it.copy(loading = true, catalogError = null) }
        viewModelScope.launch {
            val config = mutableState.value.config
            var catalog = remote
            var catalogError: RpcError? = null
            if (config == null || config.catalogs.isEmpty()) {
                catalog = emptyMap()
            } else {
                try {
                    catalog = repository.catalog(config).associateBy { it.packageName }
                } catch (failure: RpcException) {
                    catalogError = failure.toError()
                }
            }
            remote = catalog
            reloadLocalState()
            mutableState.update {
                it.copy(
                    items = mergedItems(),
                    catalogError = catalogError,
                    loading = false,
                )
            }
            if (refreshPending) {
                refreshPending = false
                refresh()
            }
        }
    }

    /** Rescans local APKs and managed packages; cheap enough for onResume. */
    fun refreshLocal() {
        viewModelScope.launch {
            reloadLocalState()
            mutableState.update { it.copy(items = mergedItems()) }
        }
    }

    fun importLocalApk(file: File) {
        importLocal { localCatalog.import(file) }
    }

    fun importLocalApk(uri: Uri) {
        importLocal { localCatalog.import(uri) }
    }

    private fun importLocal(load: () -> LocalApk) {
        if (mutableState.value.action == ActionState.Running) return
        mutableState.update { it.copy(action = ActionState.Running) }
        viewModelScope.launch {
            val result = try {
                val apk = withContext(Dispatchers.IO) { load() }
                reloadLocalState()
                mutableState.update { it.copy(items = mergedItems()) }
                ActionState.Succeeded(app.getString(R.string.apps_imported, apk.name))
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: RpcException) {
                ActionState.Failed(failure.toError())
            } catch (failure: IOException) {
                ActionState.Failed(
                    RpcException(
                        ErrorCode.IO_ERROR,
                        failure.message ?: "import failed",
                        failure,
                    ).toError(),
                )
            } catch (failure: SecurityException) {
                ActionState.Failed(
                    RpcException(
                        ErrorCode.PERMISSION_DENIED,
                        failure.message ?: "cannot read the APK",
                        failure,
                    ).toError(),
                )
            } catch (failure: SecurityException) {
                ActionState.Failed(
                    RpcException(
                        ErrorCode.PERMISSION_DENIED,
                        failure.message ?: "permission denied",
                        failure,
                    ).toError(),
                )
            } catch (failure: IllegalStateException) {
                ActionState.Failed(
                    RpcException(
                        ErrorCode.INTERNAL,
                        failure.message ?: "cannot persist the App state",
                        failure,
                    ).toError(),
                )
            } catch (failure: Exception) {
                ActionState.Failed(
                    RpcException(
                        ErrorCode.INTERNAL,
                        failure.message ?: failure.javaClass.simpleName,
                        failure,
                    ).toError(),
                )
            }
            mutableState.update { it.copy(action = result) }
        }
    }

    fun perform(action: AppAction, item: AppItem) {
        val current = mutableState.value
        if (item.packageName in current.busy) return
        if (SystemdConnection.state.value.connection !is Connection.Connected) return
        val available = item.available
        if (action != AppAction.UNINSTALL && available == null) return
        if (action == AppAction.UNINSTALL && !item.managed) return
        mutableState.update {
            it.copy(busy = it.busy + item.packageName, action = ActionState.Running)
        }
        viewModelScope.launch {
            val result = try {
                when (action) {
                    AppAction.INSTALL, AppAction.UPDATE -> {
                        repository.install(checkNotNull(available), item.installed?.label)
                        addManaged(item.packageName)
                        ActionState.Succeeded(
                            app.getString(
                                if (action == AppAction.INSTALL) R.string.apps_installed else R.string.apps_updated,
                                item.name,
                            ),
                        )
                    }
                    AppAction.UNINSTALL -> {
                        repository.remove(item.packageName)
                        removeManaged(item.packageName)
                        ActionState.Succeeded(app.getString(R.string.apps_uninstalled, item.name))
                    }
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: RpcException) {
                ActionState.Failed(failure.toError())
            } catch (failure: IOException) {
                ActionState.Failed(
                    RpcException(ErrorCode.IO_ERROR, failure.message ?: failure.javaClass.simpleName, failure).toError(),
                )
            } catch (failure: SecurityException) {
                ActionState.Failed(
                    RpcException(
                        ErrorCode.PERMISSION_DENIED,
                        failure.message ?: "permission denied",
                        failure,
                    ).toError(),
                )
            } catch (failure: IllegalStateException) {
                ActionState.Failed(
                    RpcException(
                        ErrorCode.INTERNAL,
                        failure.message ?: "cannot persist the App state",
                        failure,
                    ).toError(),
                )
            } catch (failure: Exception) {
                ActionState.Failed(
                    RpcException(
                        ErrorCode.INTERNAL,
                        failure.message ?: failure.javaClass.simpleName,
                        failure,
                    ).toError(),
                )
            } finally {
                mutableState.update { it.copy(busy = it.busy - item.packageName) }
            }
            mutableState.update { it.copy(action = result) }
            refreshLocal()
        }
    }

    /** Reacts to the "更新应用列表" button: uploads the server list and shows the planned changes. */
    fun updateAppList() {
        val current = mutableState.value.update
        if (current == AppListUpdateState.Planning || current is AppListUpdateState.Review) return
        if (current == AppListUpdateState.Applying) return
        if (SystemdConnection.state.value.connection !is Connection.Connected) {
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
                network.planAppList(appState.managedApps)
            } catch (failure: RpcException) {
                mutableState.update { it.copy(update = AppListUpdateState.Failed(failure.toError())) }
                return@launch
            }
            if (review.plan.entries.isEmpty()) {
                apply(review, emptyList())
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
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                val code = if (failure is IOException) ErrorCode.IO_ERROR else ErrorCode.INTERNAL
                RpcException(
                    code,
                    app.getString(R.string.apps_update_list_blocklist_failed, failure.message.orEmpty()),
                    failure,
                ).toError()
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
        val review = (mutableState.value.update as? AppListUpdateState.Review)?.review ?: return
        viewModelScope.launch { apply(review, selected.toList()) }
    }

    /** Closes the review without writing; teksystemd drops the plan on the next upload. */
    fun dismissAppList() {
        if (mutableState.value.update !is AppListUpdateState.Review) return
        mutableState.update {
            it.copy(update = AppListUpdateState.Done(app.getString(R.string.apps_update_list_cancelled)))
        }
    }

    private suspend fun apply(review: AppListReview, selected: List<AppListChangeKey>) {
        mutableState.update { it.copy(update = AppListUpdateState.Applying) }
        val update = try {
            val result = network.applyAppList(selected)
            AppListUpdateState.Done(
                app.getString(
                    R.string.apps_update_list_synced,
                    result.synced,
                    result.inserted,
                    result.updated,
                    result.deleted,
                    result.storeRows,
                    result.serviceRows,
                    review.dropped,
                ),
            )
        } catch (failure: RpcException) {
            AppListUpdateState.Failed(failure.toError())
        }
        mutableState.update { it.copy(update = update) }
        if (update is AppListUpdateState.Done) refresh()
    }

    private fun failUpdate(code: ErrorCode, @StringRes message: Int) {
        val error = RpcException(code, app.getString(message)).toError()
        mutableState.update { it.copy(update = AppListUpdateState.Failed(error)) }
    }

    private suspend fun reloadLocalState() = reloadMutex.withLock {
        mutableState.update { it.copy(managedError = null) }
        local = indexLocal(readLocalApks())
        managed = ProductRuntime.state.value?.managedApps.orEmpty().toSet()
        val scan = scanInstalled(managed)
        installed = scan.installed
        if (scan.absent.isNotEmpty()) {
            val remaining = managed - scan.absent
            try {
                ProductRuntime.updateManagedApps(remaining.toList())
                managed = remaining
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                val code = if (failure is IOException) ErrorCode.IO_ERROR else ErrorCode.INTERNAL
                mutableState.update {
                    it.copy(
                        managedError = RpcException(
                            code,
                            app.getString(R.string.apps_managed_write_failed, failure.message.orEmpty()),
                            failure,
                        ).toError(),
                    )
                }
            }
        }
    }

    private suspend fun readLocalApks(): List<LocalApk> = withContext(Dispatchers.IO) {
        try {
            localCatalog.list()
        } catch (failure: IOException) {
            Log.w(TAG, "Could not read the local APK catalog", failure)
            emptyList()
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
        val installed: Map<String, InstalledApp>,
        /** Packages PackageManager definitively reports as not installed. */
        val absent: Set<String>,
    )

    /**
     * Queries PackageManager only for packages tekit manages. Other installed apps never reach
     * the list. A package that vanished through another entry point is reported as absent so the
     * caller can drop its record.
     */
    private suspend fun scanInstalled(packages: Set<String>): InstalledScan = withContext(Dispatchers.IO) {
        val packageManager = app.packageManager
        val found = LinkedHashMap<String, InstalledApp>()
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
            info.toInstalled(packageManager)?.let { (name, installedApp) ->
                found[name] = installedApp
            }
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

    private fun PackageInfo.toInstalled(packageManager: PackageManager): Pair<String, InstalledApp>? {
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
        return packageName to InstalledApp(
            versionCode = longVersionCode,
            versionName = versionName,
            label = label,
            icon = icon,
        )
    }

    /**
     * Rows are the union of catalog offers, local APKs and tekit-managed installs. The installed
     * state is attached only to managed packages, so an app installed outside tekit cannot leak
     * into the list.
     */
    private fun mergedItems(): List<AppItem> {
        val rows = LinkedHashMap<String, RowBuilder>()
        for (catalogApp in remote.values) {
            val available = AvailableApp.fromCatalog(catalogApp) ?: continue
            rows.getOrPut(catalogApp.packageName) { RowBuilder(catalogApp.packageName) }.offer(available)
        }
        for (apk in local.values) {
            val available = AvailableApp.fromLocal(apk) ?: continue
            rows.getOrPut(apk.packageName) { RowBuilder(apk.packageName) }.offer(available)
        }
        for (packageName in managed) {
            rows.getOrPut(packageName) { RowBuilder(packageName) }.managed = true
        }
        return rows.values
            .map { it.build() }
            .filter { it.packageName != Endpoints.APP_PACKAGE }
            .sortedWith(compareBy({ it.name.lowercase() }, { it.packageName }))
    }

    /** Several imported APKs can share a package; the highest version represents it. */
    private fun indexLocal(apks: List<LocalApk>): Map<String, LocalApk> =
        apks.groupBy { it.packageName }.mapValues { (_, versions) -> versions.maxBy { it.versionCode } }

    private inner class RowBuilder(val packageName: String) {
        var candidate: AvailableApp? = null
        var managed = false

        fun offer(available: AvailableApp) {
            val current = candidate
            if (current == null || available.versionCode > current.versionCode) candidate = available
        }

        fun build(): AppItem {
            val installedApp = if (managed) installed[packageName] else null
            val available = candidate
            val name = installedApp?.label?.takeIf { it.isNotBlank() }
                ?: available?.name?.takeIf { it.isNotBlank() }
                ?: packageName
            return AppItem(
                packageName = packageName,
                name = name,
                installed = installedApp,
                available = available,
                managed = managed,
                icon = installedApp?.icon ?: available?.icon,
            )
        }
    }

    private companion object {
        const val TAG = "AppList"
    }
}
