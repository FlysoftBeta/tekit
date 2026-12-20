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

/**
 * The App-facing control point of the VPN. The service does the work on [worker], so start, stop and
 * reload are serialized; [state] and [kernelReload] are the only state the App observes.
 */
object VpnController {
    internal const val ACTION_START = "app.tekit.vpn.START"
    internal const val ACTION_STOP = "app.tekit.vpn.STOP"
    internal const val ACTION_RELOAD = "app.tekit.vpn.RELOAD"

    // The mihomo kernel is process-wide, so cleanup must finish before a replacement service starts
    // it. One daemon thread also keeps the descriptor hand-off order deterministic.
    internal val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "tekit-vpn")
    }.asCoroutineDispatcher()

    private val mutableState = MutableStateFlow<VpnState>(VpnState.Stopped)
    val state: StateFlow<VpnState> = mutableState.asStateFlow()

    private val mutableKernelReload = MutableStateFlow<KernelReloadState>(KernelReloadState.Idle)
    val kernelReload: StateFlow<KernelReloadState> = mutableKernelReload.asStateFlow()

    /** The system consent dialog, or null when the App already holds VPN permission. */
    fun consentIntent(context: Context): Intent? = VpnService.prepare(context)

    fun start(context: Context) {
        context.startForegroundService(
            Intent(context, TekitVpnService::class.java).setAction(ACTION_START),
        )
    }

    fun stop(context: Context) {
        context.startService(Intent(context, TekitVpnService::class.java).setAction(ACTION_STOP))
    }

    /**
     * Re-reads the mihomo profile and applies it without recreating the VPN or its TUN device.
     * The forwarder role has no kernel, so it ignores reload.
     */
    fun reload(context: Context) {
        if (VpnProcessMode.current == VpnProcessMode.FORWARDER) return
        if (mutableState.value !is VpnState.Running) {
            mutableKernelReload.value = KernelReloadState.Failed("VPN is not running")
            return
        }
        if (mutableKernelReload.value is KernelReloadState.Running) return
        mutableKernelReload.value = KernelReloadState.Running
        try {
            context.startService(
                Intent(context, TekitVpnService::class.java).setAction(ACTION_RELOAD),
            )
        } catch (failure: RuntimeException) {
            mutableKernelReload.value =
                KernelReloadState.Failed("could not request a reload: ${failure.describe()}")
        }
    }

    fun dismissKernelReload() {
        mutableKernelReload.value = KernelReloadState.Idle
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
}
