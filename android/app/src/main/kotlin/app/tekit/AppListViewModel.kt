package app.tekit

import android.app.Application
import android.content.Intent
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
import app.tekit.protocol.MdmApp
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
    SUBSCRIBED(R.string.apps_source_subscribed),
    INSTALLED(R.string.apps_source_installed),
}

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
    fun toMdmApp(config: AppConfig, displayName: String?): MdmApp = MdmApp(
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
        fun fromCatalog(app: CatalogApp, config: AppConfig): AvailableApp? {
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

internal enum class AppAction { SUBSCRIBE, UPDATE, REMOVE, NONE }

/** One row of the Apps screen, merged from the subscription set, installed apps and catalogs. */
internal data class AppItem(
    val packageName: String,
    val name: String,
    val installed: InstalledApp?,
    val available: AvailableApp?,
    val subscribed: Boolean,
    val sources: Set<AppSource>,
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
    val subscriptionError: RpcError? = null,
    val action: ActionState = ActionState.Idle,
    val update: AppListUpdateState = AppListUpdateState(),
) {
    fun actionFor(item: AppItem): AppAction {
        val available = item.available
        if (!item.subscribed) {
            return if (available != null) AppAction.SUBSCRIBE else AppAction.NONE
        }
        val installedVersion = item.installed?.versionCode
        if (installedVersion == null) {
            return if (available != null) AppAction.SUBSCRIBE else AppAction.NONE
        }
        return if (available != null && installedVersion < available.versionCode.toLong()) {
            AppAction.UPDATE
        } else {
            AppAction.REMOVE
        }
    }
}

internal class AppListViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application
    private val repository = ProductRepository(application)
    private val network = NetworkRepository(application)
    private val localCatalog = LocalCatalog(application)
    private val subscriptions = SubscriptionStore(application)
    private val mutableState = MutableStateFlow(AppListUiState())
    val state: StateFlow<AppListUiState> = mutableState.asStateFlow()

    private var remote: Map<String, CatalogApp> = emptyMap()
    private var local: Map<String, LocalApk> = emptyMap()
    private var installed: Map<String, InstalledApp> = emptyMap()
    private var subscribed: Set<String> = emptySet()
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

    /** Reloads the catalogs and the local state (subscription set, installed apps, imported APKs). */
    fun refresh() {
        if (mutableState.value.loading) {
            refreshPending = true
            return
        }
        mutableState.update { it.copy(loading = true, catalogError = null, subscriptionError = null) }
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

    /** Rescans local APKs, installed packages and the subscription set; cheap enough for onResume. */
    fun refreshLocal() {
        viewModelScope.launch {
            reloadLocalState()
            mutableState.update { it.copy(items = mergedItems()) }
        }
    }

    fun importLocalApk(uri: Uri) {
        if (mutableState.value.action == ActionState.Running) return
        mutableState.update { it.copy(action = ActionState.Running) }
        viewModelScope.launch {
            val result = try {
                val apk = withContext(Dispatchers.IO) { localCatalog.import(uri) }
                reloadLocalState()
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
        val action = current.actionFor(item)
        if (action == AppAction.NONE) return
        val available = item.available
        if (action != AppAction.REMOVE && available == null) return
        val config = current.config ?: AppConfig()
        mutableState.update {
            it.copy(busy = it.busy + item.packageName, action = ActionState.Running)
        }
        viewModelScope.launch {
            val result = try {
                when (action) {
                    AppAction.REMOVE -> {
                        repository.remove(item.packageName)
                        persistSubscribed(subscribed - item.packageName)
                        ActionState.Succeeded(app.getString(R.string.apps_unsubscribed, item.name))
                    }
                    AppAction.SUBSCRIBE -> {
                        repository.install(config, checkNotNull(available), item.installed?.label)
                        persistSubscribed(subscribed + item.packageName)
                        ActionState.Succeeded(app.getString(R.string.apps_subscribed, item.name))
                    }
                    AppAction.UPDATE -> {
                        repository.install(config, checkNotNull(available), item.installed?.label)
                        persistSubscribed(subscribed + item.packageName)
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
            refreshLocal()
        }
    }

    /** Reacts to the "更新应用列表" button: refreshes the OEM list and syncs both MDM databases. */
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
                val refresh = network.refreshAppList(mutableState.value.config)
                AppListUpdateState(
                    message = app.getString(
                        R.string.apps_update_list_synced,
                        refresh.sync.synced,
                        refresh.sync.inserted,
                        refresh.sync.updated,
                        refresh.sync.deleted,
                        refresh.sync.storeRows,
                        refresh.sync.serviceRows,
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

    private suspend fun reloadLocalState() {
        local = indexLocal(readLocalApks())
        installed = scanInstalled()
        subscribed = readSubscribed()
    }

    private suspend fun readLocalApks(): List<LocalApk> = withContext(Dispatchers.IO) {
        try {
            localCatalog.list()
        } catch (failure: IOException) {
            Log.w(TAG, "Could not read the local APK catalog", failure)
            emptyList()
        }
    }

    private suspend fun readSubscribed(): Set<String> {
        var failure: IllegalStateException? = null
        val stored = withContext(Dispatchers.IO) {
            try {
                subscriptions.read()
            } catch (error: IllegalStateException) {
                error.logSubscriptions()
                failure = error
                emptySet()
            }
        }
        failure?.let { error ->
            mutableState.update {
                it.copy(
                    subscriptionError = RpcException(
                        ErrorCode.INTERNAL,
                        app.getString(R.string.apps_subscription_error, error.message.orEmpty()),
                    ).toError(),
                )
            }
        }
        return stored
    }

    private suspend fun persistSubscribed(updated: Set<String>) {
        withContext(Dispatchers.IO) { subscriptions.write(updated) }
        subscribed = updated
    }

    /** Installed apps with a launcher entry are shown directly; everything else needs a source. */
    private suspend fun scanInstalled(): Map<String, InstalledApp> = withContext(Dispatchers.IO) {
        val packageManager = app.packageManager
        val launchers = try {
            packageManager.queryIntentActivities(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER),
                0,
            ).mapNotNull { it.activityInfo?.packageName }.toSet()
        } catch (failure: RuntimeException) {
            Log.w(TAG, "Could not list the launcher activities", failure)
            return@withContext emptyMap()
        }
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
            .filter { it.packageName != Endpoints.APP_PACKAGE && it.packageName in launchers }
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
            val available = AvailableApp.fromCatalog(catalogApp, config) ?: continue
            rows.getOrPut(catalogApp.packageName) { RowBuilder(catalogApp.packageName) }.apply {
                sources += AppSource.CATALOG
                offer(available)
            }
        }
        for (apk in local.values) {
            val available = AvailableApp.fromLocal(apk) ?: continue
            rows.getOrPut(apk.packageName) { RowBuilder(apk.packageName) }.apply {
                sources += AppSource.LOCAL
                // A locally imported APK is the highest-priority install source.
                offer(available)
            }
        }
        for (packageName in subscribed) {
            rows.getOrPut(packageName) { RowBuilder(packageName) }.apply {
                sources += AppSource.SUBSCRIBED
                subscribed = true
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

    private class RowBuilder(private val packageName: String) {
        val sources = linkedSetOf<AppSource>()
        var candidate: AvailableApp? = null
        var subscribed = false
        var installed: InstalledApp? = null

        fun offer(available: AvailableApp) {
            val current = candidate
            if (current == null || available.versionCode >= current.versionCode) candidate = available
        }

        fun build(): AppItem {
            val installedApp = installed
            val available = candidate
            val name = installedApp?.label?.takeIf { it.isNotBlank() }
                ?: available?.name?.takeIf { it.isNotBlank() }
                ?: packageName
            return AppItem(
                packageName = packageName,
                name = name,
                installed = installedApp,
                available = available,
                subscribed = subscribed,
                sources = sources,
                icon = available?.icon ?: installedApp?.icon,
            )
        }
    }

    private companion object {
        const val TAG = "AppList"
    }
}
