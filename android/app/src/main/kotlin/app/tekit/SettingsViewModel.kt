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
    val config: AppConfig? = null,
    val catalogs: List<String> = emptyList(),
    val mocks: MockToggles = MockToggles(),
    val dirty: Boolean = false,
    val saving: Boolean = false,
    val action: ActionState = ActionState.Idle,
)

/** Edits the App configuration: catalog server roots and the network mock toggles. */
internal class SettingsViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application
    private val mutableState = MutableStateFlow(SettingsUiState())
    val state: StateFlow<SettingsUiState> = mutableState.asStateFlow()

    init {
        load(ProductRuntime.config.value)
        viewModelScope.launch {
            ProductRuntime.config.collect { config ->
                if (mutableState.value.saving || mutableState.value.dirty) return@collect
                load(config)
            }
        }
    }

    private fun load(config: AppConfig?) {
        mutableState.value = SettingsUiState(
            config = config,
            catalogs = config?.catalogs.orEmpty(),
            mocks = config?.mocks ?: MockToggles(),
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
    }

    fun save() {
        val state = mutableState.value
        if (state.saving) return
        val catalogs = state.catalogs.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val invalid = catalogs.firstOrNull { !isServerRoot(it) }
        if (invalid != null) {
            mutableState.update {
                it.copy(
                    action = ActionState.Failed(
                        RpcException(
                            ErrorCode.BAD_REQUEST,
                            app.getString(R.string.settings_catalog_invalid, invalid),
                        ).toError(),
                    ),
                )
            }
            return
        }
        mutableState.update { it.copy(saving = true, action = ActionState.Running) }
        viewModelScope.launch {
            try {
                ProductRuntime.updateConfig(AppConfig(catalogs = catalogs, mocks = state.mocks))
                mutableState.update {
                    it.copy(
                        catalogs = catalogs,
                        config = ProductRuntime.config.value,
                        dirty = false,
                        saving = false,
                        action = ActionState.Succeeded(app.getString(R.string.settings_saved)),
                    )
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
    }

    private fun saveFailed(code: ErrorCode, failure: Exception) {
        mutableState.update {
            it.copy(
                saving = false,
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

    /** The catalog setting is the server root ending in `/`; the App appends the manifest path. */
    private fun isServerRoot(text: String): Boolean {
        if (!text.endsWith('/')) return false
        val url = text.toHttpUrlOrNull() ?: return false
        if (url.scheme != "http" && url.scheme != "https") return false
        return url.encodedPath == "/" && url.query == null && url.fragment == null
    }
}
