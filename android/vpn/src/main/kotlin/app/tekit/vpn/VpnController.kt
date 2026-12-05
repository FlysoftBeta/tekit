package app.tekit.vpn

import android.content.Context
import android.content.Intent
import android.net.VpnService
import app.tekit.protocol.describe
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

sealed interface KernelReloadState {
    data object Idle : KernelReloadState
    data object Running : KernelReloadState
    data object Succeeded : KernelReloadState
    data class Failed(val message: String) : KernelReloadState
}

object VpnController {
    internal const val ACTION_START = "app.tekit.vpn.START"
    internal const val ACTION_STOP = "app.tekit.vpn.STOP"
    internal const val ACTION_RELOAD = "app.tekit.vpn.RELOAD"

    // The kernel is process-wide, so cleanup must finish before a replacement service can start it.
    internal val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "tekit-vpn")
    }.asCoroutineDispatcher()

    private val mutableState = MutableStateFlow<VpnState>(VpnState.Stopped)
    val state: StateFlow<VpnState> = mutableState.asStateFlow()

    private val mutableKernelReload = MutableStateFlow<KernelReloadState>(KernelReloadState.Idle)
    val kernelReload: StateFlow<KernelReloadState> = mutableKernelReload.asStateFlow()

    fun consentIntent(context: Context): Intent? = VpnService.prepare(context)

    fun start(context: Context) {
        context.startForegroundService(Intent(context, TekitVpnService::class.java).setAction(ACTION_START))
    }

    fun stop(context: Context) {
        context.startService(Intent(context, TekitVpnService::class.java).setAction(ACTION_STOP))
    }

    /** Re-reads the mihomo profile and applies it without recreating the VPN or its TUN device. */
    fun reload(context: Context) {
        if (mutableState.value !is VpnState.Running) {
            mutableKernelReload.value = KernelReloadState.Failed("VPN is not running")
            return
        }
        if (mutableKernelReload.value is KernelReloadState.Running) return
        mutableKernelReload.value = KernelReloadState.Running
        try {
            context.startService(Intent(context, TekitVpnService::class.java).setAction(ACTION_RELOAD))
        } catch (failure: RuntimeException) {
            mutableKernelReload.value = KernelReloadState.Failed("could not request a reload: ${failure.describe()}")
        }
    }

    internal fun starting() {
        mutableKernelReload.value = KernelReloadState.Idle
        mutableState.value = VpnState.Starting
    }

    internal fun running(state: VpnState.Running) {
        mutableState.value = state
    }

    internal fun ended(failure: VpnState.Failed?) {
        mutableKernelReload.value = KernelReloadState.Idle
        mutableState.value = failure ?: VpnState.Stopped
    }

    internal fun reloading() {
        mutableKernelReload.value = KernelReloadState.Running
    }

    internal fun reloadSucceeded() {
        mutableKernelReload.value = KernelReloadState.Succeeded
    }

    internal fun reloadFailed(message: String) {
        mutableKernelReload.value = KernelReloadState.Failed(message)
    }

    fun dismissKernelReload() {
        mutableKernelReload.value = KernelReloadState.Idle
    }
}
