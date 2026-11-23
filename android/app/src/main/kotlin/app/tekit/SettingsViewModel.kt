package app.tekit

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.tekit.protocol.AppConfig
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrl

internal data class SettingsUiState(
    val catalogs: List<String> = emptyList(),
    val dirty: Boolean = false,
    val saving: Boolean = false,
    val action: ActionState = ActionState.Idle,
)

/** Edits the App-side device configuration; persistence goes through [ProductRuntime]. */
internal class SettingsViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application
    private val mutableState = MutableStateFlow(SettingsUiState())
    val state: StateFlow<SettingsUiState> = mutableState.asStateFlow()

    private var base: AppConfig? = null

    init {
        val config = ProductRuntime.config.value
        base = config
        mutableState.value = SettingsUiState(catalogs = config?.catalogs.orEmpty())
        viewModelScope.launch {
            ProductRuntime.config.collect { current ->
                if (mutableState.value.dirty) return@collect
                base = current
                mutableState.update { it.copy(catalogs = current?.catalogs.orEmpty()) }
            }
        }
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
            state.copy(catalogs = state.catalogs.filterIndexed { at, _ -> at != index }, dirty = true)
        }
    }

    fun save() {
        val state = mutableState.value
        if (state.saving) return
        val catalogs = state.catalogs.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val invalid = catalogs.firstOrNull { !isHttpUrl(it) }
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
                val config = (ProductRuntime.config.value ?: base ?: AppConfig()).copy(catalogs = catalogs)
                ProductRuntime.updateConfig(config)
                base = ProductRuntime.config.value
                mutableState.update {
                    it.copy(
                        catalogs = catalogs,
                        dirty = false,
                        saving = false,
                        action = ActionState.Succeeded(app.getString(R.string.settings_catalogs_saved)),
                    )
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
                saving = false,
                action = ActionState.Failed(
                    RpcException(
                        code,
                        app.getString(
                            R.string.settings_catalogs_save_failed,
                            failure.message ?: failure.javaClass.simpleName,
                        ),
                        failure,
                    ).toError(),
                ),
            )
        }
    }

    private fun isHttpUrl(text: String): Boolean = try {
        val url = text.toHttpUrl()
        url.scheme == "http" || url.scheme == "https"
    } catch (failure: IllegalArgumentException) {
        false
    }
}
