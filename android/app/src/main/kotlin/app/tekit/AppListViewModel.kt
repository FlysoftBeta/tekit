package app.tekit

import android.app.Application
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.util.Log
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

internal data class InstalledApp(
    val versionCode: Long,
    val versionName: String?,
    val label: String,
)

internal enum class AppAction { SUBSCRIBE, UPDATE, REMOVE }

/** One row of the Apps screen, built from the server catalog or a locally imported APK. */
internal data class AppItem(
    val packageName: String,
    val name: String,
    val versionCode: Int,
    val versionName: String,
    val size: Long,
    val md5: String,
    val signature: String?,
    val source: String,
    val appId: Int,
    val rating: Int,
    val local: Boolean,
    val icon: ImageBitmap? = null,
)

internal data class AppListUiState(
    val config: AppConfig? = null,
    val items: List<AppItem> = emptyList(),
    val managed: Set<String> = emptySet(),
    val installed: Map<String, InstalledApp> = emptyMap(),
    val busy: Set<String> = emptySet(),
    val loading: Boolean = false,
    val catalogError: RpcError? = null,
    val managedError: RpcError? = null,
    val action: ActionState = ActionState.Idle,
) {
    val configured: Boolean get() = config != null

    fun actionFor(item: AppItem): AppAction {
        if (item.packageName !in managed) return AppAction.SUBSCRIBE
        val installedVersion = installed[item.packageName]?.versionCode
        return if (installedVersion != null && installedVersion < item.versionCode.toLong()) {
            AppAction.UPDATE
        } else {
            AppAction.REMOVE
        }
    }
}

internal class AppListViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application
    private val repository = ProductRepository(application)
    private val localCatalog = LocalCatalog(application)
    private val mutableState = MutableStateFlow(AppListUiState())
    val state: StateFlow<AppListUiState> = mutableState.asStateFlow()

    private var remote: Map<String, CatalogApp> = emptyMap()
    private var local: Map<String, LocalApk> = emptyMap()
    private var refreshPending = false

    init {
        refreshLocal()
        viewModelScope.launch {
            ProductRuntime.config.collect { config ->
                val previous = mutableState.value.config
                mutableState.update { it.copy(config = config) }
                when {
                    config == null -> {
                        remote = emptyMap()
                        mutableState.update {
                            it.copy(
                                items = mergedItems(),
                                managed = emptySet(),
                                catalogError = null,
                                managedError = null,
                                action = ActionState.Idle,
                            )
                        }
                    }
                    previous != config -> refresh()
                }
            }
        }
        viewModelScope.launch {
            EngConnection.state
                .map { it.connection is Connection.Connected }
                .distinctUntilChanged()
                .collect { connected ->
                    if (connected && mutableState.value.configured) refresh()
                }
        }
    }

    /** Reloads the server catalog and the MDM membership from eng. */
    fun refresh() {
        val config = mutableState.value.config ?: return
        if (mutableState.value.loading) {
            refreshPending = true
            return
        }
        mutableState.update { it.copy(loading = true, catalogError = null, managedError = null) }
        viewModelScope.launch {
            var catalog = remote
            var catalogError: RpcError? = null
            try {
                catalog = repository.catalog(config).associateBy { it.packageName }
            } catch (failure: RpcException) {
                catalogError = failure.toError()
            }
            var managed = mutableState.value.managed
            var managedError: RpcError? = null
            if (EngConnection.state.value.connection is Connection.Connected) {
                try {
                    managed = repository.managedPackages()
                } catch (failure: RpcException) {
                    managedError = failure.toError()
                }
            }
            val packageNames = catalog.values.map { it.packageName } + local.values.map { it.packageName }
            val installed = installedVersions(packageNames)
            remote = catalog
            mutableState.update {
                it.copy(
                    items = mergedItems(),
                    managed = managed,
                    installed = installed,
                    catalogError = catalogError,
                    managedError = managedError,
                    loading = false,
                )
            }
            if (refreshPending) {
                refreshPending = false
                refresh()
            }
        }
    }

    /** Rescans local APKs and refreshes installed package versions; cheap and safe on resume. */
    fun refreshLocal() {
        viewModelScope.launch {
            val apks = try {
                withContext(Dispatchers.IO) { localCatalog.list() }
            } catch (failure: IOException) {
                Log.w(TAG, "Could not read the local APK catalog", failure)
                emptyList()
            }
            local = indexLocal(apks)
            mutableState.update { it.copy(items = mergedItems()) }
            refreshInstalled()
        }
    }

    fun refreshInstalled() {
        viewModelScope.launch {
            val installed = installedVersions(mutableState.value.items.map { it.packageName })
            mutableState.update { it.copy(installed = installed) }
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
                mutableState.update { it.copy(items = mergedItems()) }
                refreshInstalled()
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
        val config = current.config
        if (item.packageName in current.busy) return
        if (EngConnection.state.value.connection !is Connection.Connected) return
        val action = current.actionFor(item)
        if (action != AppAction.REMOVE) {
            if (config == null || item.signature == null) return
        }
        mutableState.update {
            it.copy(busy = it.busy + item.packageName, action = ActionState.Running)
        }
        viewModelScope.launch {
            val result = try {
                when (action) {
                    AppAction.REMOVE -> {
                        repository.remove(item.packageName)
                        mutableState.update { it.copy(managed = it.managed - item.packageName) }
                        ActionState.Succeeded(app.getString(R.string.apps_unsubscribed, item.name))
                    }
                    AppAction.SUBSCRIBE -> {
                        upsert(checkNotNull(config), item)
                        mutableState.update { it.copy(managed = it.managed + item.packageName) }
                        ActionState.Succeeded(app.getString(R.string.apps_subscribed, item.name))
                    }
                    AppAction.UPDATE -> {
                        upsert(checkNotNull(config), item)
                        ActionState.Succeeded(app.getString(R.string.apps_updated, item.name))
                    }
                }
            } catch (failure: RpcException) {
                ActionState.Failed(failure.toError())
            } finally {
                mutableState.update { it.copy(busy = it.busy - item.packageName) }
            }
            mutableState.update { it.copy(action = result) }
            refreshInstalled()
        }
    }

    private suspend fun upsert(config: AppConfig, item: AppItem) {
        if (item.local) return upsertLocal(config, item)
        val catalogApp = remote[item.packageName]
            ?: throw RpcException(ErrorCode.NOT_FOUND, "catalog entry ${item.packageName} is gone")
        repository.select(config, catalogApp, mutableState.value.installed[item.packageName]?.label)
    }

    private suspend fun upsertLocal(config: AppConfig, item: AppItem) {
        val signature = item.signature
            ?: throw RpcException(ErrorCode.BAD_REQUEST, "local APK has no signature")
        val file = withContext(Dispatchers.IO) { localCatalog.copyToApkDir(item.md5) }
        repository.upsert(
            MdmApp(
                // Local APKs have no server-side appId; the MDM lookup key is the package name.
                appId = item.appId,
                name = item.name,
                packageName = item.packageName,
                downloadUrl = config.download.url(item.md5),
                versionCode = item.versionCode,
                versionName = item.versionName,
                size = file.length(),
                rating = item.rating,
                signature = signature,
                md5 = item.md5,
            ),
            file,
        )
    }

    @Suppress("DEPRECATION")
    private suspend fun installedVersions(packages: Collection<String>): Map<String, InstalledApp> =
        withContext(Dispatchers.IO) {
            val packageManager = app.packageManager
            packages.mapNotNull { packageName ->
                val info = try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
                    } else {
                        packageManager.getPackageInfo(packageName, 0)
                    }
                } catch (failure: PackageManager.NameNotFoundException) {
                    return@mapNotNull null
                }
                val label = info.applicationInfo?.let {
                    try {
                        packageManager.getApplicationLabel(it).toString()
                    } catch (failure: RuntimeException) {
                        null
                    }
                } ?: packageName
                packageName to InstalledApp(
                    info.longVersionCode,
                    info.versionName,
                    label,
                )
            }.toMap()
        }

    private fun mergedItems(): List<AppItem> {
        val merged = LinkedHashMap<String, AppItem>()
        for (catalogApp in remote.values) {
            merged[catalogApp.packageName] = catalogApp.toItem()
        }
        for (apk in local.values) {
            merged[apk.packageName] = apk.toItem()
        }
        return merged.values
            .filter { it.packageName != Endpoints.APP_PACKAGE }
            .sortedBy { it.name.lowercase() }
    }

    /** Several imported APKs can share a package; the highest version represents it. */
    private fun indexLocal(apks: List<LocalApk>): Map<String, LocalApk> =
        apks.groupBy { it.packageName }.mapValues { (_, versions) -> versions.maxBy { it.versionCode } }

    private fun CatalogApp.toItem(): AppItem = AppItem(
        packageName = packageName,
        name = name,
        versionCode = versionCode,
        versionName = versionName,
        size = size,
        md5 = md5,
        signature = signature,
        source = source ?: "",
        appId = appId,
        rating = rating,
        local = false,
    )

    private fun LocalApk.toItem(): AppItem = AppItem(
        packageName = packageName,
        name = name,
        versionCode = versionCode,
        versionName = versionName,
        size = size,
        md5 = md5,
        signature = signature,
        source = app.getString(R.string.apps_source_local),
        appId = 0,
        rating = 0,
        local = true,
        icon = icon,
    )

    private companion object {
        const val TAG = "AppList"
    }
}
