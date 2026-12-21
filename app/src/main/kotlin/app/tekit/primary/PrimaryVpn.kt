package app.tekit.primary

import app.tekit.primary.apps.PendingInstalls
import app.tekit.protocol.describe
import app.tekit.state.AppConfig
import app.tekit.state.AppState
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
    val hasManagementAuthority: () -> Boolean,
    private val isPolicyReady: () -> Boolean,
    private val updateConfig: suspend ((AppConfig) -> AppConfig) -> AppState,
    private val requestReload: () -> Unit,
    private val reportError: (String) -> Unit,
) {
    private val intentLock = Mutex()

    val state get() = VpnController.state
    val kernelReload get() = VpnController.kernelReload

    /** Checks Android policy and the current settled intent before the service can run. */
    fun canRun(): Boolean = isPolicyReady() && canRecover()

    fun canRecover(): Boolean = canApplyPolicy(enabled = true)

    fun canApplyPolicy(enabled: Boolean): Boolean = hasManagementAuthority() && policyIntent() == enabled

    fun policyIntent(): Boolean? = record.loadedState?.takeUnless { it.installerConfigPending }?.vpnWanted

    fun retry() {
        if (canRecover()) PrimaryVpnStartup.requestReconciliation()
    }

    fun setWanted(wanted: Boolean) {
        scope.launch {
            if (record.awaitLoad() != null) return@launch
            intentLock.withLock {
                if (record.state.vpnWanted != wanted) persistWanted(wanted)
            }
            PrimaryVpnStartup.requestReconciliation()
        }
    }

    fun reload() = requestReload()

    fun dismissKernelReload() = VpnController.dismissKernelReload()

    /** Saves process lookup and applies it to the running kernel. */
    suspend fun setFindProcess(enabled: Boolean) {
        withContext(Dispatchers.IO) { updateConfig { it.copy(findProcess = enabled) } }
        if (state.value is VpnState.Running) reload()
    }

    /** Serializes local policy reconciliation after load with changes to the saved intent. */
    suspend fun withIntent(action: (Boolean) -> Unit) =
        intentLock.withLock { action(record.state.vpnWanted) }

    /** Called under the runtime's publication lock. */
    fun onStatePublished(previous: AppState, next: AppState, initial: Boolean) {
        if (initial || previous.installerConfigPending || previous.vpnWanted != next.vpnWanted ||
            previous.config != next.config || previous.managedApps != next.managedApps
        ) {
            refreshConfig(next)
        }
    }

    /** Publishes a settled VPN config under the runtime's publication lock. */
    fun refreshConfig(state: AppState) {
        if (state.installerConfigPending) return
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

    private fun persistWanted(wanted: Boolean) {
        try {
            record.persist { it.copy(vpnWanted = wanted) }
        } catch (failure: RuntimeException) {
            reportError("保存 VPN 状态失败：${failure.describe()}")
        }
    }

    private fun VpnState.wasLive(): Boolean =
        this is VpnState.Starting || this is VpnState.Running || this is VpnState.Failed
}
