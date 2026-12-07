package app.tekit

import android.app.Application
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.tekit.protocol.AppConfig
import app.tekit.protocol.MockToggles
import app.tekit.protocol.RpcError
import app.tekit.protocol.RpcException
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnState
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** The five fixed network mock endpoints; each switch is one [MockToggles] field. */
internal enum class MockOption(@StringRes val label: Int) {
    TEA_MANAGE(R.string.mock_teamanage),
    USER_STRATEGY(R.string.mock_user_strategy),
    DEV_STRATEGY(R.string.mock_dev_strategy),
    WOB_SITE(R.string.mock_wob_site),
    APP_SITE(R.string.mock_app_site),
    ;

    fun enabled(toggles: MockToggles): Boolean = when (this) {
        TEA_MANAGE -> toggles.teaManage
        USER_STRATEGY -> toggles.userStrategy
        DEV_STRATEGY -> toggles.devStrategy
        WOB_SITE -> toggles.wobSite
        APP_SITE -> toggles.appSite
    }

    fun toggle(toggles: MockToggles, enabled: Boolean): MockToggles = when (this) {
        TEA_MANAGE -> toggles.copy(teaManage = enabled)
        USER_STRATEGY -> toggles.copy(userStrategy = enabled)
        DEV_STRATEGY -> toggles.copy(devStrategy = enabled)
        WOB_SITE -> toggles.copy(wobSite = enabled)
        APP_SITE -> toggles.copy(appSite = enabled)
    }
}

internal data class ConfigUiState(
    val mocks: MockToggles = MockToggles(),
    val usbDebugging: Boolean = false,
    val autoActivation: Boolean = true,
    val findProcess: Boolean = false,
    /** A change is not persisted yet; blocks reloading the configuration under the user's edits. */
    val dirty: Boolean = false,
    val action: ActionState = ActionState.Idle,
)

/**
 * Edits the App configuration shown on the system tab: the network mock toggles, the process
 * lookup, USB debugging and auto activation. Every change is persisted
 * automatically; rapid changes are coalesced into one write.
 */
internal class ConfigViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application
    private val mutableState = MutableStateFlow(ConfigUiState())
    val state: StateFlow<ConfigUiState> = mutableState.asStateFlow()
    private var saveJob: Job? = null
    private var syncedConfig: AppConfig? = null

    init {
        load(ProductRuntime.config.value)
        viewModelScope.launch {
            ProductRuntime.config.collect { config ->
                if (mutableState.value.dirty || config == syncedConfig) return@collect
                load(config)
            }
        }
    }

    private fun load(config: AppConfig?) {
        syncedConfig = config
        val defaults = AppConfig()
        mutableState.value = ConfigUiState(
            mocks = config?.mocks ?: defaults.mocks,
            usbDebugging = config?.usbDebugging ?: defaults.usbDebugging,
            autoActivation = config?.autoActivation ?: defaults.autoActivation,
            findProcess = config?.findProcess ?: defaults.findProcess,
        )
    }

    fun setMock(option: MockOption, enabled: Boolean) {
        mutableState.update { state ->
            if (option.enabled(state.mocks) == enabled) return@update state
            state.copy(
                mocks = option.toggle(state.mocks, enabled),
                dirty = true,
                action = ActionState.Idle,
            )
        }
        scheduleSave()
    }

    fun setUsbDebugging(enabled: Boolean) {
        mutableState.update { state ->
            if (state.usbDebugging == enabled) return@update state
            state.copy(usbDebugging = enabled, dirty = true, action = ActionState.Idle)
        }
        scheduleSave()
    }

    fun setAutoActivation(enabled: Boolean) {
        mutableState.update { state ->
            if (state.autoActivation == enabled) return@update state
            state.copy(autoActivation = enabled, dirty = true, action = ActionState.Idle)
        }
        scheduleSave()
    }

    fun setFindProcess(enabled: Boolean) {
        mutableState.update { state ->
            if (state.findProcess == enabled) return@update state
            state.copy(findProcess = enabled, dirty = true, action = ActionState.Idle)
        }
        scheduleSave()
    }

    private fun scheduleSave() {
        saveJob?.cancel()
        saveJob = viewModelScope.launch {
            delay(SAVE_DEBOUNCE_MS)
            persist()
        }
    }

    private suspend fun persist() {
        val snapshot = mutableState.value
        val config = AppConfig(
            mocks = snapshot.mocks,
            usbDebugging = snapshot.usbDebugging,
            autoActivation = snapshot.autoActivation,
            findProcess = snapshot.findProcess,
        )
        val previous = syncedConfig ?: AppConfig()
        try {
            ProductRuntime.updateConfig(config)
            syncedConfig = config
            // The kernel takes the process-lookup setting only when it (re)loads its config.
            if (previous.findProcess != config.findProcess && VpnController.state.value is VpnState.Running) {
                VpnController.reload(app)
            }
            mutableState.update { current ->
                val unchanged = current.mocks == snapshot.mocks &&
                    current.usbDebugging == snapshot.usbDebugging &&
                    current.autoActivation == snapshot.autoActivation &&
                    current.findProcess == snapshot.findProcess
                if (unchanged) {
                    current.copy(dirty = false, action = ActionState.Idle)
                } else {
                    current
                }
            }
        } catch (failure: RpcException) {
            val error = RpcError(failure.code, app.getString(R.string.config_save_failed, failure.message))
            mutableState.update { it.copy(action = ActionState.Failed(error)) }
        }
    }

    private companion object {
        const val SAVE_DEBOUNCE_MS = 400L
    }
}
