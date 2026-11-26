package app.tekit

import android.app.Application
import android.content.pm.ApplicationInfo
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
import app.tekit.protocol.CatalogApp
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmAppRow
import app.tekit.protocol.RpcError
import app.tekit.protocol.RpcException
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Where one row's data comes from; a row can carry several sources at once. */
internal enum class AppSource(@StringRes val label: Int) {
    CATALOG(R.string.apps_source_catalog),
    LOCAL(R.string.apps_source_local),
    MDM(R.string.apps_source_mdm),
    INSTALLED(R.string.apps_source_installed),
}

internal data class InstalledApp(
    val versionCode: Long,
    val versionName: String?,
    val label: String,
    val icon: ImageBitmap?,
)

internal enum class SubscriptionKind { CATALOG, LOCAL, MDM }

/**
 * Everything the App needs to write the MDM row and install the APK for a list row. A row without
 * a subscription can only be displayed (an installed app that is not distributed by tekit).
 */
internal data class Subscription(
    val kind: SubscriptionKind,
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
) {
    companion object {
        fun fromCatalog(app: CatalogApp, config: AppConfig): Subscription? {
            if (app.md5.isBlank() || app.signature.isBlank() || app.packageName.isBlank()) return null
            return Subscription(
                kind = SubscriptionKind.CATALOG,
                appId = app.appId,
                name = app.name.ifBlank { app.packageName },
                packageName = app.packageName,
                versionCode = app.versionCode,
                versionName = app.versionName,
                size = app.size,
                md5 = app.md5,
                signature = app.signature,
                rating = app.rating,
                downloadUrl = app.apkUrl ?: config.download.url(app.md5),
                local = false,
            )
        }

        fun fromLocal(apk: LocalApk): Subscription? {
            val signature = apk.signature ?: return null
            return Subscription(
                kind = SubscriptionKind.LOCAL,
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
            )
        }

        fun fromRow(row: MdmAppRow, config: AppConfig): Subscription? {
            if (row.md5.isBlank() || row.androidSignature.isBlank() || row.packageName.isBlank()) return null
            return Subscription(
                kind = SubscriptionKind.MDM,
                appId = row.appId,
                name = row.name.ifBlank { row.packageName },
                packageName = row.packageName,
                versionCode = row.versionCode,
                versionName = row.versionName,
                size = row.size,
                md5 = row.md5,
                signature = row.androidSignature,
                rating = row.rating.toInt(),
                downloadUrl = row.downloadUrl.ifBlank { config.download.url(row.md5) },
                local = false,
            )
        }
    }
}

internal enum class AppAction { SUBSCRIBE, UPDATE, REMOVE, NONE }

/** One row of the Apps screen, merged from the catalog, local APKs, MDM rows and the device. */
internal data class AppItem(
    val packageName: String,
    val name: String,
    val versionCode: Int,
    val versionName: String,
    val sources: Set<AppSource>,
    val managed: Boolean,
    val installed: InstalledApp?,
    val subscription: Subscription?,
    val icon: ImageBitmap? = null,
)

internal data class AppListUpdateState(
    val running: Boolean = false,
    val message: String? = null,
    val error: RpcError? = null,
)

internal data class AppListUiState(
    val config: AppConfig? = null,
    val items: List<AppItem> = emptyList(),
    val busy: Set<String> = emptySet(),
    val loading: Boolean = false,
    val catalogError: RpcError? = null,
    val mdmError: RpcError? = null,
    val action: ActionState = ActionState.Idle,
    val update: AppListUpdateState = AppListUpdateState(),
) {
    fun actionFor(item: AppItem): AppAction {
        if (!item.managed) {
            return if (item.subscription != null) AppAction.SUBSCRIBE else AppAction.NONE
        }
        val installedVersion = item.installed?.versionCode
        val canUpdate = installedVersion != null &&
            item.versionCode > installedVersion &&
            item.subscription != null
        return if (canUpdate) AppAction.UPDATE else AppAction.REMOVE
    }
}

internal class AppListViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application
    private val repository = ProductRepository(application)
    private val network = NetworkRepository(application)
    private val localCatalog = LocalCatalog(application)
    private val mutableState = MutableStateFlow(AppListUiState())
    val state: StateFlow<AppListUiState> = mutableState.asStateFlow()

    private var remote: Map<String, CatalogApp> = emptyMap()
    private var local: Map<String, LocalApk> = emptyMap()
    private var managed: Map<String, MdmAppRow> = emptyMap()
    private var installed: Map<String, InstalledApp> = emptyMap()
    private var refreshPending = false

    init {
        refreshLocal()
        viewModelScope.launch {
            ProductRuntime.config.collect { config ->
                val previous = mutableState.value.config
                mutableState.update { it.copy(config = config) }
                if (previous != config) refresh()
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

    /** Reloads the catalog, the MDM rows and the installed apps. */
    fun refresh() {
        if (mutableState.value.loading) {
            refreshPending = true
            return
        }
        mutableState.update { it.copy(loading = true, catalogError = null, mdmError = null) }
        viewModelScope.launch {
            val config = mutableState.value.config
            var catalog = remote
            var catalogError: RpcError? = null
            if (config != null) {
                if (config.catalogs.isEmpty()) {
                    catalog = emptyMap()
                } else {
                    try {
                        catalog = repository.catalog(config).associateBy { it.packageName }
                    } catch (failure: RpcException) {
                        catalogError = failure.toError()
                    }
                }
            }
            var managedRows = managed
            var mdmError: RpcError? = null
            if (SystemdConnection.state.value.connection is Connection.Connected) {
                try {
                    managedRows = repository.managedRows().associateBy { it.packageName }
                } catch (failure: RpcException) {
                    mdmError = failure.toError()
                }
            }
            val installedApps = scanInstalled()
            remote = catalog
            managed = managedRows
            installed = installedApps
            mutableState.update {
                it.copy(
                    items = mergedItems(),
                    catalogError = catalogError,
                    mdmError = mdmError,
                    loading = false,
                )
            }
            if (refreshPending) {
                refreshPending = false
                refresh()
            }
        }
    }

    /** Rescans local APKs and the installed packages; cheap enough to run on every resume. */
    fun refreshLocal() {
        viewModelScope.launch {
            val apks = try {
                withContext(Dispatchers.IO) { localCatalog.list() }
            } catch (failure: IOException) {
                Log.w(TAG, "Could not read the local APK catalog", failure)
                emptyList()
            }
            local = indexLocal(apks)
            installed = scanInstalled()
            mutableState.update { it.copy(items = mergedItems()) }
        }
    }

    fun refreshInstalled() {
        viewModelScope.launch {
            installed = scanInstalled()
            mutableState.update { it.copy(items = mergedItems()) }
        }
    }

    fun importLocalApk(uri: Uri) {
        if (mutableState.value.action == ActionState.Running) return
        mutableState.update { it.copy(action = ActionState.Running) }
        viewModelScope.launch {
            val result = try {
                val apk = withContext(Dispatchers.IO) { localCatalog.import(uri) }
                val apks = withContext(Dispatchers.IO) { localCatalog.list() }
                local = indexLocal(apks)
                installed = scanInstalled()
                mutableState.update { it.copy(items = mergedItems()) }
                ActionState.Succeeded(app.getString(R.string.apps_imported, apk.name))
            } catch (failure: RpcException) {
                ActionState.Failed(failure.toError())
            } catch (failure: Exception) {
                ActionState.Failed(
                    RpcException(
                        ErrorCode.IO_ERROR,
                        failure.message ?: "import failed",
                        failure,
                    ).toError(),
                )
            }
            mutableState.update { it.copy(action = result) }
        }
    }

    fun toggle(item: AppItem) {
        val current = mutableState.value
        if (item.packageName in current.busy) return
        if (SystemdConnection.state.value.connection !is Connection.Connected) return
        val config = current.config ?: return
        val action = current.actionFor(item)
        if (action == AppAction.NONE) return
        val subscription = item.subscription
        if (action != AppAction.REMOVE && subscription == null) return
        mutableState.update {
            it.copy(busy = it.busy + item.packageName, action = ActionState.Running)
        }
        viewModelScope.launch {
            val result = try {
                when (action) {
                    AppAction.REMOVE -> {
                        repository.remove(item.packageName)
                        ActionState.Succeeded(app.getString(R.string.apps_unsubscribed, item.name))
                    }
                    AppAction.SUBSCRIBE -> {
                        install(config, checkNotNull(subscription), item)
                        ActionState.Succeeded(app.getString(R.string.apps_subscribed, item.name))
                    }
                    AppAction.UPDATE -> {
                        install(config, checkNotNull(subscription), item)
                        ActionState.Succeeded(app.getString(R.string.apps_updated, item.name))
                    }
                    AppAction.NONE -> ActionState.Idle
                }
            } catch (failure: RpcException) {
                ActionState.Failed(failure.toError())
            } catch (failure: IOException) {
                ActionState.Failed(
                    RpcException(ErrorCode.IO_ERROR, failure.message ?: failure.javaClass.simpleName, failure).toError(),
                )
            } finally {
                mutableState.update { it.copy(busy = it.busy - item.packageName) }
            }
            mutableState.update { it.copy(action = result) }
            refresh()
        }
    }

    private suspend fun install(config: AppConfig, subscription: Subscription, item: AppItem) {
        val apk = repository.fetchApk(config, subscription)
        repository.install(config, subscription, apk, item.installed?.label)
    }

    /** Reacts to the "更新应用列表" button: replays the recorded V7 query and syncs both MDM DBs. */
    fun updateAppList() {
        if (mutableState.value.update.running) return
        if (SystemdConnection.state.value.connection !is Connection.Connected) {
            mutableState.update {
                it.copy(
                    update = AppListUpdateState(
                        error = RpcException(
                            ErrorCode.UNAVAILABLE,
                            app.getString(R.string.apps_update_list_daemon_required),
                        ).toError(),
                    ),
                )
            }
            return
        }
        mutableState.update { it.copy(update = AppListUpdateState(running = true)) }
        viewModelScope.launch {
            val update = try {
                val refresh = network.refreshAppList()
                AppListUpdateState(
                    message = app.getString(
                        R.string.apps_update_list_synced,
                        refresh.sync.synced,
                        refresh.sync.inserted,
                        refresh.sync.deleted,
                        refresh.dropped,
                    ),
                )
            } catch (failure: RpcException) {
                AppListUpdateState(error = failure.toError())
            }
            mutableState.update { it.copy(update = update) }
            if (update.error == null) refresh()
        }
    }

    /** Installed apps are part of the list; system packages are covered by catalogs and MDM rows. */
    @Suppress("DEPRECATION")
    private suspend fun scanInstalled(): Map<String, InstalledApp> = withContext(Dispatchers.IO) {
        val packageManager = app.packageManager
        val infos = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getInstalledPackages(PackageManager.PackageInfoFlags.of(0))
            } else {
                packageManager.getInstalledPackages(0)
            }
        } catch (failure: RuntimeException) {
            Log.w(TAG, "Could not list the installed packages", failure)
            return@withContext emptyMap()
        }
        infos.asSequence()
            .filter { it.packageName != Endpoints.APP_PACKAGE }
            .filter { info ->
                val flags = info.applicationInfo?.flags ?: 0
                flags and ApplicationInfo.FLAG_SYSTEM == 0 ||
                    flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP != 0
            }
            .mapNotNull { info -> info.toInstalled(packageManager) }
            .toMap()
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

    private fun mergedItems(): List<AppItem> {
        val config = mutableState.value.config ?: AppConfig()
        val rows = LinkedHashMap<String, RowBuilder>()
        for (catalogApp in remote.values) {
            val subscription = Subscription.fromCatalog(catalogApp, config) ?: continue
            rows.getOrPut(catalogApp.packageName) { RowBuilder(catalogApp.packageName) }.apply {
                sources += AppSource.CATALOG
                if (candidate == null) candidate = subscription
            }
        }
        for (apk in local.values) {
            val subscription = Subscription.fromLocal(apk) ?: continue
            rows.getOrPut(apk.packageName) { RowBuilder(apk.packageName) }.apply {
                sources += AppSource.LOCAL
                // A locally imported APK is the highest-priority install source.
                candidate = subscription
                icon = apk.icon
            }
        }
        for (row in managed.values) {
            val subscription = Subscription.fromRow(row, config)
            rows.getOrPut(row.packageName) { RowBuilder(row.packageName) }.apply {
                sources += AppSource.MDM
                managed = true
                if (candidate == null) candidate = subscription
            }
        }
        for ((packageName, installedApp) in installed) {
            rows.getOrPut(packageName) { RowBuilder(packageName) }.apply {
                sources += AppSource.INSTALLED
                installed = installedApp
            }
        }
        return rows.values
            .map { it.build() }
            .sortedWith(compareBy({ it.name.lowercase() }, { it.packageName }))
    }

    /** Several imported APKs can share a package; the highest version represents it. */
    private fun indexLocal(apks: List<LocalApk>): Map<String, LocalApk> =
        apks.groupBy { it.packageName }.mapValues { (_, versions) -> versions.maxBy { it.versionCode } }

    private class RowBuilder(val packageName: String) {
        val sources = linkedSetOf<AppSource>()
        var candidate: Subscription? = null
        var managed = false
        var installed: InstalledApp? = null
        var icon: ImageBitmap? = null

        fun build(): AppItem {
            val installedApp = installed
            val subscription = candidate
            val name = installedApp?.label?.takeIf { it.isNotBlank() }
                ?: subscription?.name?.takeIf { it.isNotBlank() }
                ?: packageName
            return AppItem(
                packageName = packageName,
                name = name,
                versionCode = subscription?.versionCode ?: installedApp?.versionCode?.toInt() ?: 0,
                versionName = subscription?.versionName
                    ?: installedApp?.versionName
                    ?: (installedApp?.versionCode?.toString()).orEmpty(),
                sources = sources,
                managed = managed,
                installed = installedApp,
                subscription = subscription,
                icon = icon ?: installedApp?.icon,
            )
        }
    }

    private companion object {
        const val TAG = "AppList"
    }
}
