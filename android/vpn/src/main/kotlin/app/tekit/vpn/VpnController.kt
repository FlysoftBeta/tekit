package app.tekit.vpn

import android.content.Context
import android.content.Intent
import android.net.VpnService
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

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
    private var runningService: TekitVpnService? = null

    fun consentIntent(context: Context): Intent? = VpnService.prepare(context)

    fun start(context: Context) {
        context.startForegroundService(Intent(context, TekitVpnService::class.java).setAction(ACTION_START))
    }

    fun stop(context: Context) {
        context.startService(Intent(context, TekitVpnService::class.java).setAction(ACTION_STOP))
    }

    fun dashboardUrl(): String? {
        val running = state.value as? VpnState.Running ?: return null
        return "http://${running.controller}/ui/?hostname=127.0.0.1&port=9097&secret=${running.secret}"
    }

    suspend fun saveProfile(context: Context, text: String): String? = withContext(worker) {
        val store = ProfileStore(context)
        store.save(text) ?: runningService?.reloadProfile(store.homeDir.absolutePath, text)
    }

    internal fun starting() {
        mutableState.value = VpnState.Starting
    }

    internal fun running(service: TekitVpnService, state: VpnState.Running) {
        runningService = service
        mutableState.value = state
    }

    internal fun ended(failure: VpnState.Failed?) {
        runningService = null
        mutableState.value = failure ?: VpnState.Stopped
    }
}
