package app.tekit.primary

import app.tekit.primary.apps.PendingInstalls
import app.tekit.protocol.describe
import app.tekit.state.AppConfig
import app.tekit.state.AppState
import app.tekit.vpn.CrossProfileVpnSession
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnState
import app.tekit.vpn.VpnStateSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Applies the Primary's persisted VPN intent and publishes the configuration used by the VPN. */
internal class PrimaryVpn(
    private val scope: CoroutineScope,
    private val record: PrimaryState,
    private val updateConfig: suspend ((AppConfig) -> AppConfig) -> AppState,
    private val requestReload: () -> Unit,
    private val reportError: (String) -> Unit,
) {
    private val intentLock = Mutex()

    val state get() = VpnController.state
    val kernelReload get() = VpnController.kernelReload
    val session get() = CrossProfileVpnSession.state

    fun setWanted(wanted: Boolean) {
        scope.launch {
            record.awaitLoad()
            intentLock.withLock {
                if (!record.loaded || (record.state.vpnWanted != wanted && !persistWanted(wanted))) return@withLock
                CrossProfileVpnSession.setVpnWanted(wanted)
            }
            PrimaryVpnStartup.onVpnIntentChanged()
        }
    }

    fun reload() = requestReload()

    fun dismissKernelReload() = VpnController.dismissKernelReload()

    /** Saves process lookup and applies it to the running kernel. */
    suspend fun setFindProcess(enabled: Boolean) {
        withContext(Dispatchers.IO) { updateConfig { it.copy(findProcess = enabled) } }
        if (state.value is VpnState.Running) reload()
    }

    /** Serializes local policy reconciliation with changes to the saved intent. */
    suspend fun withIntent(action: (Boolean) -> Unit) {
        intentLock.withLock {
            if (record.loaded) action(record.state.vpnWanted)
        }
    }

    /** Called under the runtime's publication lock. */
    fun onStatePublished(previous: AppState, next: AppState, initial: Boolean) {
        if (initial || previous.vpnWanted != next.vpnWanted ||
            previous.config != next.config || previous.managedApps != next.managedApps
        ) {
            refreshConfig(next)
        }
        if (initial) CrossProfileVpnSession.setVpnWanted(next.vpnWanted)
    }

    /** Called under the same lock after a pending install changes outside the record. */
    fun refreshConfig(state: AppState) {
        VpnStateSource.publish(if (state.vpnWanted) vpnConfigOf(state, PendingInstalls.snapshot()) else null)
    }

    fun observeStops() {
        scope.launch {
            var previous = state.value
            state.collect { state ->
                if (record.state.vpnWanted && previous.wasLive() && state is VpnState.Stopped) {
                    reportError("工作资料 VPN 已停止，正在检查策略并重试")
                }
                previous = state
            }
        }
    }

    private fun persistWanted(wanted: Boolean): Boolean =
        try {
            record.persist { it.copy(vpnWanted = wanted) }
            true
        } catch (failure: RuntimeException) {
            reportError("保存 VPN 状态失败：${failure.describe()}")
            false
        }

    private fun VpnState.wasLive(): Boolean =
        this is VpnState.Starting || this is VpnState.Running || this is VpnState.Failed
}
