package app.tekit

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcError
import app.tekit.protocol.RpcException
import app.tekit.vpn.MdmUpdateWindow
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnState
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal data class UpdateWindowUiState(
    val enabled: Boolean = false,
    val busy: Boolean = false,
    val expiresAt: Long? = null,
    val failure: RpcError? = null,
)

/**
 * Owns the "allow system app updates" switch. The window has two halves that must agree: eng's
 * decision window and the VPN's MDM query window. Both live for five minutes; the eng side is the
 * expiry authority because it survives an App restart, while [MdmUpdateWindow] expires on its own.
 */
internal class UpdateWindowViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application
    private val mutableState = MutableStateFlow(UpdateWindowUiState())
    val state: StateFlow<UpdateWindowUiState> = mutableState.asStateFlow()
    private var expiryJob: Job? = null

    init {
        viewModelScope.launch {
            EngConnection.state
                .map { it.connection is Connection.Connected }
                .distinctUntilChanged()
                .collect { connected ->
                    if (connected) syncFromEng() else turnOffLocally()
                }
        }
        viewModelScope.launch {
            VpnController.state.collect { vpn ->
                if (mutableState.value.enabled && vpn !is VpnState.Running) turnOff()
            }
        }
        viewModelScope.launch {
            MdmUpdateWindow.active.collect { active ->
                if (mutableState.value.enabled && !active) turnOff()
            }
        }
    }

    fun setEnabled(enabled: Boolean) {
        if (mutableState.value.busy || mutableState.value.enabled == enabled) return
        if (enabled) enable() else turnOff()
    }

    private fun enable() {
        if (!canEnable()) return
        mutableState.update { it.copy(busy = true, failure = null) }
        viewModelScope.launch {
            try {
                val window = EngConnection.call(Methods.EngSetSystemUpdateWindow, true)
                if (!window.active) {
                    mutableState.update {
                        it.copy(busy = false, failure = RpcException(ErrorCode.INTERNAL, app.getString(R.string.settings_updates_refused)).toError())
                    }
                    return@launch
                }
                MdmUpdateWindow.activate(window.expiresAt ?: (System.currentTimeMillis() + WINDOW_MS))
                mutableState.update { it.copy(enabled = true, busy = false, expiresAt = window.expiresAt) }
                scheduleExpiry(window.expiresAt)
            } catch (failure: RpcException) {
                mutableState.update { it.copy(busy = false, failure = failure.toError()) }
            }
        }
    }

    private fun turnOff() {
        expiryJob?.cancel()
        expiryJob = null
        MdmUpdateWindow.clear()
        mutableState.update { it.copy(enabled = false, expiresAt = null) }
        if (EngConnection.state.value.connection is Connection.Connected) {
            viewModelScope.launch {
                try {
                    EngConnection.call(Methods.EngSetSystemUpdateWindow, false)
                } catch (failure: RpcException) {
                    mutableState.update { it.copy(failure = failure.toError()) }
                }
            }
        }
    }

    /** eng is gone, so its window expires by itself; only the in-process VPN half must be closed. */
    private fun turnOffLocally() {
        if (!mutableState.value.enabled) return
        expiryJob?.cancel()
        expiryJob = null
        MdmUpdateWindow.clear()
        mutableState.update { it.copy(enabled = false, expiresAt = null) }
    }

    private fun syncFromEng() {
        viewModelScope.launch {
            val window = try {
                EngConnection.call(Methods.EngGetSystemUpdateWindow, Unit)
            } catch (failure: RpcException) {
                Log.w(TAG, "Could not read the system update window", failure)
                return@launch
            }
            if (mutableState.value.busy) return@launch
            if (!window.active || VpnController.state.value !is VpnState.Running) {
                turnOffLocally()
                return@launch
            }
            MdmUpdateWindow.activate(window.expiresAt ?: (System.currentTimeMillis() + WINDOW_MS))
            mutableState.update { it.copy(enabled = true, expiresAt = window.expiresAt) }
            scheduleExpiry(window.expiresAt)
        }
    }

    private fun scheduleExpiry(expiresAt: Long?) {
        expiryJob?.cancel()
        if (expiresAt == null) return
        expiryJob = viewModelScope.launch {
            delay((expiresAt - System.currentTimeMillis()).coerceAtLeast(0))
            if (mutableState.value.enabled) turnOff()
        }
    }

    private fun canEnable(): Boolean =
        EngConnection.state.value.connection is Connection.Connected &&
            VpnController.state.value is VpnState.Running

    private companion object {
        const val TAG = "UpdateWindow"
        const val WINDOW_MS = 5 * 60 * 1000L
    }
}
