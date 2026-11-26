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
    val saving: Boolean = false,
    val action: ActionState = ActionState.Idle,
) {
    val mocks: MockToggles get() = config?.mocks ?: MockToggles()
}

/** Edits the only App-side settings left: the network mock toggles. */
internal class SettingsViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application
    private val mutableState = MutableStateFlow(SettingsUiState())
    val state: StateFlow<SettingsUiState> = mutableState.asStateFlow()

    init {
        viewModelScope.launch {
            ProductRuntime.config.collect { config ->
                if (mutableState.value.saving) return@collect
                mutableState.update { it.copy(config = config) }
            }
        }
    }

    fun setMock(option: MockOption, enabled: Boolean) {
        val current = mutableState.value.config ?: AppConfig()
        if (option.enabled(current.mocks) == enabled) return
        val updated = current.copy(mocks = option.toggle(current.mocks, enabled))
        mutableState.update {
            it.copy(config = updated, saving = true, action = ActionState.Running)
        }
        viewModelScope.launch {
            try {
                ProductRuntime.updateConfig(updated)
                mutableState.update {
                    it.copy(saving = false, action = ActionState.Succeeded(app.getString(R.string.settings_saved)))
                }
            } catch (failure: IOException) {
                saveFailed(ErrorCode.IO_ERROR, failure)
            } catch (failure: SecurityException) {
                saveFailed(ErrorCode.PERMISSION_DENIED, failure)
            }
        }
    }

    private fun saveFailed(code: ErrorCode, failure: Exception) {
        mutableState.update {
            it.copy(
                config = ProductRuntime.config.value,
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
}
