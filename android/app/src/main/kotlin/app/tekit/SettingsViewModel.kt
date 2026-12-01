package app.tekit

import android.app.Application
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.tekit.protocol.AppConfig
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MockToggles
import app.tekit.protocol.RpcException
import java.io.IOException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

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

internal data class SettingsUiState(
    val catalogs: List<String> = emptyList(),
    val mocks: MockToggles = MockToggles(),
    val usbDebugging: Boolean = false,
    /** A change is not persisted yet; blocks reloading the configuration under the user's edits. */
    val dirty: Boolean = false,
    val action: ActionState = ActionState.Idle,
)

/**
 * Edits the App configuration: catalog server roots, the network mock toggles and USB debugging.
 * Every change is persisted automatically; rapid text edits are coalesced into one write.
 */
internal class SettingsViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application
    private val mutableState = MutableStateFlow(SettingsUiState())
    val state: StateFlow<SettingsUiState> = mutableState.asStateFlow()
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
        mutableState.value = SettingsUiState(
            catalogs = config?.catalogs.orEmpty(),
            mocks = config?.mocks ?: MockToggles(),
            usbDebugging = config?.usbDebugging ?: false,
        )
    }

    fun updateCatalog(index: Int, value: String) {
        mutableState.update { state ->
            if (index !in state.catalogs.indices) return@update state
            state.copy(
                catalogs = state.catalogs.toMutableList().also { it[index] = value },
                dirty = true,
                action = ActionState.Idle,
            )
        }
        scheduleSave()
    }

    fun addCatalog() {
        mutableState.update {
            it.copy(catalogs = it.catalogs + "", dirty = true, action = ActionState.Idle)
        }
    }

    fun removeCatalog(index: Int) {
        mutableState.update { state ->
            if (index !in state.catalogs.indices) return@update state
            state.copy(
                catalogs = state.catalogs.filterIndexed { at, _ -> at != index },
                dirty = true,
                action = ActionState.Idle,
            )
        }
        scheduleSave()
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

    private fun scheduleSave() {
        saveJob?.cancel()
        saveJob = viewModelScope.launch {
            delay(SAVE_DEBOUNCE_MS)
            persist()
        }
    }

    /**
     * Writes the current catalogs, mocks and USB-debugging toggle. An address that is not a server
     * root keeps the edit local: the field shows the error and nothing is persisted until it is
     * valid.
     */
    private suspend fun persist() {
        val snapshot = mutableState.value
        val catalogs = snapshot.catalogs.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (catalogs.any { !isServerRoot(it) }) return
        val config = AppConfig(
            catalogs = catalogs,
            mocks = snapshot.mocks,
            usbDebugging = snapshot.usbDebugging,
        )
        try {
            ProductRuntime.updateConfig(config)
            syncedConfig = config
            mutableState.update { current ->
                if (current.catalogs == snapshot.catalogs &&
                    current.mocks == snapshot.mocks &&
                    current.usbDebugging == snapshot.usbDebugging
                ) {
                    current.copy(dirty = false, action = ActionState.Idle)
                } else {
                    current
                }
            }
        } catch (failure: kotlinx.coroutines.CancellationException) {
            throw failure
        } catch (failure: IOException) {
            saveFailed(ErrorCode.IO_ERROR, failure)
        } catch (failure: SecurityException) {
            saveFailed(ErrorCode.PERMISSION_DENIED, failure)
        } catch (failure: IllegalStateException) {
            saveFailed(ErrorCode.INTERNAL, failure)
        } catch (failure: Exception) {
            saveFailed(ErrorCode.INTERNAL, failure)
        }
    }

    private fun saveFailed(code: ErrorCode, failure: Exception) {
        mutableState.update {
            it.copy(
                action = ActionState.Failed(
                    RpcException(
                        code,
                        app.getString(R.string.settings_save_failed, failure.message ?: failure.javaClass.simpleName),
                        failure,
                    ).toError(),
                ),
            )
        }
    }

    private companion object {
        const val SAVE_DEBOUNCE_MS = 400L
    }
}

/** The catalog setting is the server root ending in `/`; the App appends the manifest path. */
internal fun isServerRoot(text: String): Boolean {
    if (!text.endsWith('/')) return false
    val url = text.toHttpUrlOrNull() ?: return false
    if (url.scheme != "http" && url.scheme != "https") return false
    return url.encodedPath == "/" && url.query == null && url.fragment == null
}
