package app.tekit.vpn

import android.content.Context
import android.content.Intent
import android.net.VpnService
import app.tekit.protocol.describe
import java.net.URI
import java.net.URISyntaxException
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * The App-facing control point of the VPN. The service does the work on [worker], so start, stop and
 * reload are serialized.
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

    private val mutableTailscaleLogins = MutableStateFlow<List<TailscaleLogin>>(emptyList())
    val tailscaleLogins: StateFlow<List<TailscaleLogin>> = mutableTailscaleLogins.asStateFlow()

    internal fun tailscaleLoginChanged(id: Long, name: String, url: String?) {
        val link = url?.takeIf(::isWebUrl)
        mutableTailscaleLogins.update { requests ->
            val index = requests.indexOfFirst { it.id == id }
            when {
                link == null -> requests.filterNot { it.id == id }
                index == -1 -> requests + TailscaleLogin(id, name, link)
                requests[index].url == link -> requests
                else -> requests.toMutableList().apply { set(index, TailscaleLogin(id, name, link)) }
            }
        }
    }

    private fun isWebUrl(value: String): Boolean = try {
        val uri = URI(value)
        uri.host != null && uri.userInfo == null &&
            (uri.scheme.equals("https", ignoreCase = true) || uri.scheme.equals("http", ignoreCase = true))
    } catch (_: URISyntaxException) {
        false
    }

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

    /** Re-reads the mihomo profile and applies it without recreating the VPN or its TUN device. */
    fun reload(context: Context) {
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
        mutableTailscaleLogins.value = emptyList()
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
