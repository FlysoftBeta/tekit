package app.tekit

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.vpn.ProfileStore
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnState
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class ProfileDocument(val saved: String, val draft: String = saved) {
    val hasChanges: Boolean get() = draft != saved
}

internal data class MihomoUiState(
    val document: ProfileDocument? = null,
    val action: ActionState = ActionState.Running,
)

internal class MihomoViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application
    private val store by lazy { ProfileStore(application) }
    private val mutableState = MutableStateFlow(MihomoUiState())
    val state: StateFlow<MihomoUiState> = mutableState.asStateFlow()

    init {
        load()
    }

    fun edit(text: String) {
        mutableState.update {
            if (it.action == ActionState.Running) it else it.copy(document = it.document?.copy(draft = text))
        }
    }

    fun save() {
        val document = mutableState.value.document ?: return
        if (mutableState.value.action == ActionState.Running) return
        mutableState.update { it.copy(action = ActionState.Running) }
        viewModelScope.launch {
            try {
                val wasRunning = VpnController.state.value is VpnState.Running
                val message = localCall { VpnController.saveProfile(app, document.draft) }
                val (saved, action) = if (message == null) {
                    val success = if (wasRunning) R.string.mihomo_reloaded else R.string.mihomo_saved
                    document.draft to ActionState.Succeeded(app.getString(success))
                } else {
                    // A reload error can arrive after the validated profile was written.
                    val onDisk = try {
                        readProfile()
                    } catch (failure: RpcException) {
                        Log.w(TAG, "Could not read the profile after a save error", failure)
                        document.saved
                    }
                    onDisk to ActionState.Failed(RpcException(ErrorCode.INTERNAL, message).toError())
                }
                mutableState.update {
                    it.copy(document = ProfileDocument(saved, document.draft), action = action)
                }
            } catch (failure: RpcException) {
                mutableState.update { it.copy(action = ActionState.Failed(failure.toError())) }
            }
        }
    }

    fun acknowledgeSave() {
        mutableState.update {
            if (it.action is ActionState.Succeeded) it.copy(action = ActionState.Idle) else it
        }
    }

    private fun load() {
        mutableState.update { it.copy(document = null, action = ActionState.Running) }
        viewModelScope.launch {
            try {
                val text = readProfile()
                mutableState.update { it.copy(document = ProfileDocument(text), action = ActionState.Idle) }
            } catch (failure: RpcException) {
                mutableState.update { it.copy(action = ActionState.Failed(failure.toError())) }
            }
        }
    }

    private suspend fun readProfile(): String = localCall {
        withContext(Dispatchers.IO) { store.read() }
    }

    private companion object {
        const val TAG = "MihomoViewModel"
    }
}

private suspend fun <T> localCall(operation: suspend () -> T): T = try {
    operation()
} catch (error: CancellationException) {
    throw error
} catch (error: IOException) {
    throw RpcException(ErrorCode.IO_ERROR, error.message ?: error.javaClass.simpleName, error)
} catch (error: IllegalStateException) {
    throw RpcException(ErrorCode.INTERNAL, error.message ?: error.javaClass.simpleName, error)
} catch (error: SecurityException) {
    throw RpcException(ErrorCode.PERMISSION_DENIED, error.message ?: error.javaClass.simpleName, error)
} catch (error: LinkageError) {
    throw RpcException(ErrorCode.INTERNAL, error.message ?: error.javaClass.simpleName, error)
}
