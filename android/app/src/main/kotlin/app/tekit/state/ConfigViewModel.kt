package app.tekit.state

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.tekit.R
import app.tekit.protocol.AppConfig
import app.tekit.protocol.LocalPolicyRoutes
import app.tekit.protocol.LogCollectConfig
import app.tekit.protocol.LogKeywordPreset
import app.tekit.protocol.RpcError
import app.tekit.protocol.RpcException
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnState
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** A per-interface switch under local policy, with the label the system page shows for it. */
internal enum class LocalPolicyRoute(val label: Int) {
    TEA_MANAGE(R.string.local_policy_tea_manage),
    USER_STRATEGY(R.string.local_policy_user_strategy),
    DEV_STRATEGY(R.string.local_policy_dev_strategy),
    WOB_SITE(R.string.local_policy_wob_site),
    APP_SITE(R.string.local_policy_app_site),
    ;

    fun read(routes: LocalPolicyRoutes): Boolean = when (this) {
        TEA_MANAGE -> routes.teaManage
        USER_STRATEGY -> routes.userStrategy
        DEV_STRATEGY -> routes.devStrategy
        WOB_SITE -> routes.wobSite
        APP_SITE -> routes.appSite
    }

    fun write(routes: LocalPolicyRoutes, enabled: Boolean): LocalPolicyRoutes = when (this) {
        TEA_MANAGE -> routes.copy(teaManage = enabled)
        USER_STRATEGY -> routes.copy(userStrategy = enabled)
        DEV_STRATEGY -> routes.copy(devStrategy = enabled)
        WOB_SITE -> routes.copy(wobSite = enabled)
        APP_SITE -> routes.copy(appSite = enabled)
    }
}

internal data class ConfigUiState(
    val blockTelemetry: Boolean = true,
    val useLocalPolicy: Boolean = true,
    val localPolicy: LocalPolicyRoutes = LocalPolicyRoutes(),
    val usbDebugging: Boolean = false,
    val allowDocumentsUi: Boolean = false,
    val allowBluetooth: Boolean = false,
    val alwaysRunApps: List<String> = emptyList(),
    val autoActivation: Boolean = true,
    val findProcess: Boolean = false,
    val blockVpnConsent: Boolean = true,
    val logCollect: LogCollectConfig = LogCollectConfig(),
    /** A change is not persisted yet; blocks reloading the configuration under the user's edits. */
    val dirty: Boolean = false,
    val action: ActionState = ActionState.Idle,
)

/**
 * Edits the App configuration shown on the system tab: telemetry blocking, local policy, the
 * process lookup, the device-capability switches, the always-run apps, the log collector and auto activation. Every change is persisted
 * automatically; rapid changes are coalesced into one write.
 */
internal class ConfigViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application
    private val mutableState = MutableStateFlow(ConfigUiState())
    val state: StateFlow<ConfigUiState> = mutableState.asStateFlow()
    private var saveJob: Job? = null
    private var syncedConfig: AppConfig? = null

    init {
        load(ProductRuntime.config.value)
        viewModelScope.launch {
            ProductRuntime.config.collect { config ->
                if (mutableState.value.dirty || config == syncedConfig) return@collect
                load(config)
            }
        }
    }

    private fun load(config: AppConfig?) {
        syncedConfig = config
        val defaults = AppConfig()
        mutableState.value = ConfigUiState(
            blockTelemetry = config?.blockTelemetry ?: defaults.blockTelemetry,
            useLocalPolicy = config?.useLocalPolicy ?: defaults.useLocalPolicy,
            localPolicy = config?.localPolicy ?: defaults.localPolicy,
            usbDebugging = config?.usbDebugging ?: defaults.usbDebugging,
            allowDocumentsUi = config?.allowDocumentsUi ?: defaults.allowDocumentsUi,
            allowBluetooth = config?.allowBluetooth ?: defaults.allowBluetooth,
            alwaysRunApps = config?.alwaysRunApps ?: defaults.alwaysRunApps,
            autoActivation = config?.autoActivation ?: defaults.autoActivation,
            findProcess = config?.findProcess ?: defaults.findProcess,
            blockVpnConsent = config?.blockVpnConsent ?: defaults.blockVpnConsent,
            logCollect = config?.logCollect ?: defaults.logCollect,
        )
    }

    fun setBlockTelemetry(enabled: Boolean) {
        mutableState.update { state ->
            if (state.blockTelemetry == enabled) return@update state
            state.copy(blockTelemetry = enabled, dirty = true, action = ActionState.Idle)
        }
        scheduleSave()
    }

    fun setUseLocalPolicy(enabled: Boolean) {
        mutableState.update { state ->
            if (state.useLocalPolicy == enabled) return@update state
            state.copy(useLocalPolicy = enabled, dirty = true, action = ActionState.Idle)
        }
        scheduleSave()
    }

    fun setLocalPolicyRoute(route: LocalPolicyRoute, enabled: Boolean) {
        mutableState.update { state ->
            if (route.read(state.localPolicy) == enabled) return@update state
            state.copy(localPolicy = route.write(state.localPolicy, enabled), dirty = true, action = ActionState.Idle)
        }
        scheduleSave()
    }

    fun setUsbDebugging(enabled: Boolean) {
        mutableState.update { state ->
            if (state.usbDebugging == enabled) return@update state
            state.copy(usbDebugging = enabled, dirty = true, action = ActionState.Idle)
        }
        scheduleSave()
    }

    fun setAllowDocumentsUi(enabled: Boolean) {
        mutableState.update { state ->
            if (state.allowDocumentsUi == enabled) return@update state
            state.copy(allowDocumentsUi = enabled, dirty = true, action = ActionState.Idle)
        }
        scheduleSave()
    }

    fun setAllowBluetooth(enabled: Boolean) {
        mutableState.update { state ->
            if (state.allowBluetooth == enabled) return@update state
            state.copy(allowBluetooth = enabled, dirty = true, action = ActionState.Idle)
        }
        scheduleSave()
    }

    fun setAlwaysRunApp(packageName: String, enabled: Boolean) {
        mutableState.update { state ->
            if ((packageName in state.alwaysRunApps) == enabled) return@update state
            val apps = if (enabled) (state.alwaysRunApps + packageName).sorted() else state.alwaysRunApps - packageName
            state.copy(alwaysRunApps = apps, dirty = true, action = ActionState.Idle)
        }
        scheduleSave()
    }

    fun setAutoActivation(enabled: Boolean) {
        mutableState.update { state ->
            if (state.autoActivation == enabled) return@update state
            state.copy(autoActivation = enabled, dirty = true, action = ActionState.Idle)
        }
        scheduleSave()
    }

    fun setFindProcess(enabled: Boolean) {
        mutableState.update { state ->
            if (state.findProcess == enabled) return@update state
            state.copy(findProcess = enabled, dirty = true, action = ActionState.Idle)
        }
        scheduleSave()
    }

    fun setBlockVpnConsent(enabled: Boolean) {
        mutableState.update { state ->
            if (state.blockVpnConsent == enabled) return@update state
            state.copy(blockVpnConsent = enabled, dirty = true, action = ActionState.Idle)
        }
        scheduleSave()
    }

    fun setLogEnabled(enabled: Boolean) = editLogCollect { it.copy(enabled = enabled) }

    fun setLogBootTrigger(enabled: Boolean) = editLogCollect { it.copy(bootTrigger = enabled) }

    fun addLogKeyword(keyword: String) = editLogCollect { config ->
        val trimmed = keyword.trim()
        if (trimmed.isEmpty() || trimmed in config.keywords) config else config.copy(keywords = config.keywords + trimmed)
    }

    fun removeLogKeyword(keyword: String) = editLogCollect { it.copy(keywords = it.keywords - keyword) }

    /** Keeps the presets in declaration order, so the saved list does not depend on the toggle order. */
    fun setLogPreset(preset: LogKeywordPreset, enabled: Boolean) = editLogCollect { config ->
        val presets = if (enabled) config.presets + preset else config.presets - preset
        config.copy(presets = LogKeywordPreset.entries.filter { it in presets })
    }

    fun setLogPostTriggerSeconds(seconds: Int) = editLogCollect { it.copy(postTriggerSeconds = seconds) }

    fun setLogRetentionDays(days: Int) = editLogCollect { it.copy(retentionDays = days) }

    private fun editLogCollect(transform: (LogCollectConfig) -> LogCollectConfig) {
        mutableState.update { state ->
            val updated = transform(state.logCollect)
            if (updated == state.logCollect) return@update state
            state.copy(logCollect = updated, dirty = true, action = ActionState.Idle)
        }
        scheduleSave()
    }

    private fun scheduleSave() {
        saveJob?.cancel()
        saveJob = viewModelScope.launch {
            delay(SAVE_DEBOUNCE_MS)
            persist()
        }
    }

    private suspend fun persist() {
        val snapshot = mutableState.value
        // The always-run list can change under us when ManagedApps drops an uninstalled app, so the
        // user's edit is merged onto the current list rather than overwriting it; a removal there is
        // kept, only the user's own additions and removals are applied.
        val base = syncedConfig?.alwaysRunApps.orEmpty().toSet()
        val added = snapshot.alwaysRunApps.filterNot { it in base }
        val removed = base - snapshot.alwaysRunApps.toSet()
        val previous = syncedConfig ?: AppConfig()
        try {
            val written = ProductRuntime.update { state ->
                val current = state.config ?: AppConfig()
                val alwaysRun = (current.alwaysRunApps.filterNot { it in removed } + added).distinct().sorted()
                state.copy(
                    config = AppConfig(
                        blockTelemetry = snapshot.blockTelemetry,
                        useLocalPolicy = snapshot.useLocalPolicy,
                        localPolicy = snapshot.localPolicy,
                        usbDebugging = snapshot.usbDebugging,
                        allowDocumentsUi = snapshot.allowDocumentsUi,
                        allowBluetooth = snapshot.allowBluetooth,
                        alwaysRunApps = alwaysRun,
                        autoActivation = snapshot.autoActivation,
                        findProcess = snapshot.findProcess,
                        blockVpnConsent = snapshot.blockVpnConsent,
                        logCollect = snapshot.logCollect,
                    ),
                )
            }.config ?: previous
            syncedConfig = written
            // The kernel takes the process-lookup setting only when it (re)loads its config.
            if (previous.findProcess != written.findProcess && VpnController.state.value is VpnState.Running) {
                VpnController.reload(app)
            }
            mutableState.update { current ->
                val unchanged = current.blockTelemetry == snapshot.blockTelemetry &&
                    current.useLocalPolicy == snapshot.useLocalPolicy &&
                    current.localPolicy == snapshot.localPolicy &&
                    current.usbDebugging == snapshot.usbDebugging &&
                    current.allowDocumentsUi == snapshot.allowDocumentsUi &&
                    current.allowBluetooth == snapshot.allowBluetooth &&
                    current.alwaysRunApps == snapshot.alwaysRunApps &&
                    current.autoActivation == snapshot.autoActivation &&
                    current.findProcess == snapshot.findProcess &&
                    current.blockVpnConsent == snapshot.blockVpnConsent &&
                    current.logCollect == snapshot.logCollect
                if (unchanged) {
                    current.copy(dirty = false, action = ActionState.Idle, alwaysRunApps = written.alwaysRunApps)
                } else {
                    current
                }
            }
        } catch (failure: RpcException) {
            val error = RpcError(failure.code, app.getString(R.string.config_save_failed, failure.message))
            mutableState.update { it.copy(action = ActionState.Failed(error)) }
        }
    }

    private companion object {
        const val SAVE_DEBOUNCE_MS = 400L
    }
}
