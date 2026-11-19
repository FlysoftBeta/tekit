package app.tekit

import android.app.Application
import android.content.pm.PackageManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.tekit.protocol.BootstrapPhase
import app.tekit.protocol.BootstrapStatus
import app.tekit.protocol.CatalogApp
import app.tekit.protocol.DeviceConfig
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.Uids
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class ProductUiState(
    val config: DeviceConfig? = null,
    val serverUrl: String = "",
    val configAction: ActionState = ActionState.Idle,
    val catalog: List<CatalogApp> = emptyList(),
    val catalogAction: ActionState = ActionState.Idle,
    val managed: Set<String> = emptySet(),
    val managedAction: ActionState = ActionState.Idle,
    val busy: Set<String> = emptySet(),
    val itemAction: ActionState = ActionState.Idle,
    val installed: Set<String> = emptySet(),
    val restartPending: Boolean = false,
    val bootstrap: BootstrapStatus? = null,
    val bootstrapAction: ActionState = ActionState.Idle,
    val reconfigure: Boolean = false,
    val reboot: Boolean = false,
) {
    val configured: Boolean get() = config != null
}

internal class ProductViewModel(application: Application) : AndroidViewModel(application) {
    private val app = getApplication<Application>()
    private val repository = ProductRepository(app)
    private val mutableState = MutableStateFlow(ProductUiState())
    val state: StateFlow<ProductUiState> = mutableState.asStateFlow()

    init {
        viewModelScope.launch {
            ProductRuntime.config.collect { config ->
                mutableState.update {
                    it.copy(config = config, serverUrl = config?.serverUrl ?: it.serverUrl)
                }
                if (config != null) {
                    refreshCatalog(config)
                    refreshManaged()
                    refreshBootstrap()
                } else {
                    mutableState.update {
                        it.copy(catalog = emptyList(), managed = emptySet(), installed = emptySet(), bootstrap = null)
                    }
                }
            }
        }
        viewModelScope.launch {
            EngConnection.state
                .map { it.connection is Connection.Connected }
                .distinctUntilChanged()
                .collect { connected ->
                    if (connected && mutableState.value.configured) {
                        refreshManaged()
                        refreshBootstrap()
                    }
                }
        }
    }

    fun setServerUrl(value: String) {
        mutableState.update { it.copy(serverUrl = value) }
    }

    fun register() {
        val url = state.value.serverUrl.trim()
        if (url.isEmpty()) {
            mutableState.update { it.copy(configAction = ActionState.Failed(error("server 地址为空"))) }
            return
        }
        if (state.value.configAction == ActionState.Running) return
        mutableState.update { it.copy(configAction = ActionState.Running) }
        viewModelScope.launch {
            try {
                repository.register(url)
                mutableState.update { it.copy(configAction = ActionState.Succeeded(getString(R.string.apps_registered))) }
            } catch (failure: RpcException) {
                mutableState.update { it.copy(configAction = ActionState.Failed(failure.toError())) }
            }
        }
    }

    fun refresh() {
        val config = state.value.config ?: return
        refreshCatalog(config)
        refreshManaged()
        refreshBootstrap()
    }

    fun requestReconfigure() = mutableState.update { it.copy(reconfigure = true) }

    fun dismissReconfigure() = mutableState.update { it.copy(reconfigure = false) }

    fun reconfigure() {
        mutableState.update {
            it.copy(reconfigure = false, config = null, catalog = emptyList(), managed = emptySet())
        }
        ProductRuntime.clear()
    }

    fun requestReboot() = mutableState.update { it.copy(reboot = true) }

    fun dismissReboot() = mutableState.update { it.copy(reboot = false) }

    fun reboot() {
        mutableState.update { it.copy(reboot = false, itemAction = ActionState.Running) }
        viewModelScope.launch {
            try {
                EngConnection.call(Methods.EngReboot, Unit)
                mutableState.update { it.copy(itemAction = ActionState.Succeeded(getString(R.string.apps_reboot))) }
            } catch (failure: RpcException) {
                if (failure.code.mayHaveExecuted) {
                    mutableState.update { it.copy(itemAction = ActionState.Succeeded(getString(R.string.apps_reboot))) }
                } else {
                    mutableState.update { it.copy(itemAction = ActionState.Failed(failure.toError())) }
                }
            }
        }
    }

    fun toggle(app: CatalogApp) {
        val config = state.value.config ?: return
        if (app.packageName in state.value.busy) return
        val selected = app.packageName in state.value.managed
        mutableState.update {
            it.copy(busy = it.busy + app.packageName, itemAction = ActionState.Succeeded(getString(R.string.apps_downloading, app.packageName)))
        }
        viewModelScope.launch {
            try {
                if (selected) {
                    repository.remove(app.packageName)
                    mutableState.update {
                        it.copy(
                            managed = it.managed - app.packageName,
                            restartPending = true,
                            itemAction = ActionState.Succeeded(getString(R.string.apps_removed, app.name)),
                        )
                    }
                } else {
                    repository.select(config, app)
                    mutableState.update {
                        it.copy(
                            managed = it.managed + app.packageName,
                            restartPending = true,
                            itemAction = ActionState.Succeeded(getString(R.string.apps_changed, app.name)),
                        )
                    }
                }
            } catch (failure: RpcException) {
                mutableState.update { it.copy(itemAction = ActionState.Failed(failure.toError())) }
            } finally {
                mutableState.update { it.copy(busy = it.busy - app.packageName) }
            }
        }
    }

    fun completeBootstrap() {
        if (state.value.bootstrapAction == ActionState.Running) return
        mutableState.update { it.copy(bootstrapAction = ActionState.Running) }
        viewModelScope.launch {
            try {
                EngConnection.call(Methods.EngBootstrapComplete, Unit)
                refreshBootstrap()
                mutableState.update { it.copy(bootstrapAction = ActionState.Idle) }
            } catch (failure: RpcException) {
                mutableState.update { it.copy(bootstrapAction = ActionState.Failed(failure.toError())) }
            }
        }
    }

    private fun refreshCatalog(config: DeviceConfig) {
        mutableState.update { it.copy(catalogAction = ActionState.Running) }
        viewModelScope.launch {
            try {
                val catalog = repository.catalog(config)
                val installed = withContext(Dispatchers.IO) { installedPackages(catalog.apps) }
                mutableState.update {
                    it.copy(catalog = catalog.apps, installed = installed, catalogAction = ActionState.Idle)
                }
            } catch (failure: RpcException) {
                mutableState.update { it.copy(catalogAction = ActionState.Failed(failure.toError())) }
            }
        }
    }

    private fun refreshManaged() {
        if (state.value.managedAction == ActionState.Running) return
        mutableState.update { it.copy(managedAction = ActionState.Running) }
        viewModelScope.launch {
            try {
                val packages = repository.managedPackages()
                mutableState.update { it.copy(managed = packages, managedAction = ActionState.Idle) }
            } catch (failure: RpcException) {
                mutableState.update { it.copy(managedAction = ActionState.Failed(failure.toError())) }
            }
        }
    }

    private fun refreshBootstrap() {
        viewModelScope.launch {
            val status = try {
                EngConnection.call(Methods.EngBootstrapStatus, Unit)
            } catch (failure: RpcException) {
                if (failure.code == ErrorCode.NOT_FOUND) mutableState.update { it.copy(bootstrap = null) }
                return@launch
            }
            mutableState.update { it.copy(bootstrap = status) }
        }
    }

    private fun installedPackages(catalog: List<CatalogApp>): Set<String> {
        val manager = app.packageManager
        return catalog.mapNotNull { app ->
            try {
                manager.getApplicationInfo(app.packageName, 0)
                app.packageName
            } catch (failure: PackageManager.NameNotFoundException) {
                null
            }
        }.toSet()
    }

    private fun error(message: String): app.tekit.protocol.RpcError =
        RpcException(ErrorCode.BAD_REQUEST, message).toError()

    private fun getString(id: Int, vararg args: Any): String = app.getString(id, *args)
}
