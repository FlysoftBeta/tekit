package app.tekit

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.tekit.protocol.CatalogApp
import app.tekit.protocol.DeviceConfig
import app.tekit.protocol.RpcError
import app.tekit.protocol.RpcException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal data class AppListUiState(
    val config: DeviceConfig? = null,
    val catalog: List<CatalogApp> = emptyList(),
    val managed: Set<String> = emptySet(),
    val busy: Set<String> = emptySet(),
    val loading: Boolean = false,
    val catalogError: RpcError? = null,
    val managedError: RpcError? = null,
    val action: ActionState = ActionState.Idle,
) {
    val configured: Boolean get() = config != null
}

internal class AppListViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application
    private val repository = ProductRepository(application)
    private val mutableState = MutableStateFlow(AppListUiState())
    val state: StateFlow<AppListUiState> = mutableState.asStateFlow()

    init {
        viewModelScope.launch {
            ProductRuntime.config.collect { config ->
                val previous = mutableState.value.config
                mutableState.update { it.copy(config = config) }
                when {
                    config == null -> mutableState.update {
                        it.copy(
                            catalog = emptyList(),
                            managed = emptySet(),
                            busy = emptySet(),
                            catalogError = null,
                            managedError = null,
                            action = ActionState.Idle,
                        )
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

    fun refresh() {
        val config = mutableState.value.config ?: return
        if (mutableState.value.loading) return
        mutableState.update { it.copy(loading = true, catalogError = null, managedError = null) }
        viewModelScope.launch {
            var catalog = mutableState.value.catalog
            var catalogError: RpcError? = null
            try {
                catalog = repository.catalog(config).apps
            } catch (failure: RpcException) {
                catalogError = failure.toError()
            }
            var managed = mutableState.value.managed
            var managedError: RpcError? = null
            try {
                managed = repository.managedPackages()
            } catch (failure: RpcException) {
                managedError = failure.toError()
            }
            mutableState.update {
                it.copy(
                    catalog = catalog,
                    managed = managed,
                    catalogError = catalogError,
                    managedError = managedError,
                    loading = false,
                )
            }
        }
    }

    fun toggle(catalogApp: CatalogApp) {
        val current = mutableState.value
        val config = current.config ?: return
        if (catalogApp.packageName in current.busy) return
        if (EngConnection.state.value.connection !is Connection.Connected) return
        val subscribed = catalogApp.packageName in current.managed
        mutableState.update {
            it.copy(busy = it.busy + catalogApp.packageName, action = ActionState.Running)
        }
        viewModelScope.launch {
            val action = try {
                if (subscribed) {
                    repository.remove(catalogApp.packageName)
                    mutableState.update { it.copy(managed = it.managed - catalogApp.packageName) }
                    ActionState.Succeeded(app.getString(R.string.home_apps_unsubscribed, catalogApp.name))
                } else {
                    repository.select(config, catalogApp)
                    mutableState.update { it.copy(managed = it.managed + catalogApp.packageName) }
                    ActionState.Succeeded(app.getString(R.string.home_apps_subscribed, catalogApp.name))
                }
            } catch (failure: RpcException) {
                ActionState.Failed(failure.toError())
            } finally {
                mutableState.update { it.copy(busy = it.busy - catalogApp.packageName) }
            }
            mutableState.update { it.copy(action = action) }
        }
    }
}
