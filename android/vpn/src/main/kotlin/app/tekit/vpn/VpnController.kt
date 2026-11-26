package app.tekit.vpn

import android.content.Context
import android.content.Intent
import android.net.VpnService
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

sealed interface VpnState {
    data object Stopped : VpnState
    data object Starting : VpnState
    data class Running(val controller: String, val secret: String, val mitmPort: Int) : VpnState
    data class Failed(val message: String) : VpnState
}

object VpnController {
    internal const val ACTION_START = "app.tekit.vpn.START"
    internal const val ACTION_STOP = "app.tekit.vpn.STOP"

    // The kernel is process-wide, so cleanup must finish before a replacement service can start it.
    internal val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "tekit-vpn")
    }.asCoroutineDispatcher()

    private val mutableState = MutableStateFlow<VpnState>(VpnState.Stopped)
    val state: StateFlow<VpnState> = mutableState.asStateFlow()

    fun consentIntent(context: Context): Intent? = VpnService.prepare(context)

    fun start(context: Context) {
        context.startForegroundService(Intent(context, TekitVpnService::class.java).setAction(ACTION_START))
    }

    fun stop(context: Context) {
        context.startService(Intent(context, TekitVpnService::class.java).setAction(ACTION_STOP))
    }

    internal fun starting() {
        mutableState.value = VpnState.Starting
    }

    internal fun running(state: VpnState.Running) {
        mutableState.value = state
    }

    internal fun ended(failure: VpnState.Failed?) {
        mutableState.value = failure ?: VpnState.Stopped
    }
}
