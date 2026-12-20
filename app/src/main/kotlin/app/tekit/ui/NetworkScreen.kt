package app.tekit.ui

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.tekit.R
import app.tekit.primary.CompanionOperation
import app.tekit.sharing.PrimarySharingView
import app.tekit.sharing.PrimaryStatusSharing
import app.tekit.sharing.ProfileStatusSharingActivity
import app.tekit.state.AppConfig
import app.tekit.state.LocalPolicyConfig
import app.tekit.vpn.KernelReloadState
import app.tekit.vpn.ProfileVpnPolicy
import app.tekit.vpn.ProfileVpnReadiness
import app.tekit.vpn.VpnState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** The VPN status, kernel and local policy. */
@Composable
internal fun NetworkScreen(
    config: AppConfig,
    vpnEnabled: Boolean,
    vpnState: VpnState,
    kernelReload: KernelReloadState,
    statusSharing: PrimaryStatusSharing,
    companionConnected: Boolean,
    companionInstalled: Boolean,
    companionOperation: CompanionOperation?,
    daemonReady: Boolean,
    settingsBusy: Boolean,
    onSetupCompanion: () -> Unit,
    onEnableVpn: () -> Unit,
    onOpenAdvanced: () -> Unit,
    connectingCompanion: Boolean,
    onConnectCompanion: (PrimarySharingView) -> Unit,
    onReload: () -> Unit,
    onOpenPanel: () -> Unit,
    onEditConfig: () -> Unit,
    onOpenLocalPolicy: () -> Unit,
    onFindProcessChange: (Boolean) -> Unit,
) {
    PageContent(
        secondary = {
            SettingsSection(stringResource(R.string.network_filter_title)) {
                LinkItem(
                    title = stringResource(R.string.local_policy_title),
                    summary = stringResource(R.string.local_policy_summary),
                    icon = TekitIcons.Policy,
                    onClick = onOpenLocalPolicy,
                    value = { LocalPolicyValue(config) },
                )
            }
            if (vpnState is VpnState.Running) {
                SettingsSection(stringResource(R.string.network_connection_title)) {
                    DetailRow(
                        label = stringResource(R.string.network_controller),
                        value = vpnState.controller,
                        monospace = true,
                    )
                    DetailRow(
                        label = stringResource(R.string.network_secret),
                        value = vpnState.secret,
                        monospace = true,
                    )
                }
            }
        },
    ) {
        VpnSection(
            vpnEnabled = vpnEnabled,
            vpnState = vpnState,
            onEnableVpn = onEnableVpn,
            onOpenAdvanced = onOpenAdvanced,
        )
        CompanionConnectionSection(
            statusSharing = statusSharing,
            companionConnected = companionConnected,
            companionInstalled = companionInstalled,
            companionOperation = companionOperation,
            daemonReady = daemonReady,
            settingsBusy = settingsBusy,
            connecting = connectingCompanion,
            onConnect = onConnectCompanion,
            onSetup = onSetupCompanion,
        )
        SettingsSection(stringResource(R.string.network_kernel_title)) {
            LinkItem(
                title = stringResource(R.string.proxy_panel),
                summary = stringResource(R.string.proxy_panel_summary),
                icon = TekitIcons.Panel,
                enabled = vpnState is VpnState.Running || vpnState is VpnState.Starting,
                onClick = onOpenPanel,
            )
            LinkItem(
                title = stringResource(R.string.config_title),
                summary = stringResource(R.string.config_summary),
                icon = TekitIcons.Document,
                onClick = onEditConfig,
            )
            SwitchItem(
                title = stringResource(R.string.network_find_process),
                summary = stringResource(R.string.network_find_process_summary),
                icon = TekitIcons.ProcessLookup,
                checked = config.findProcess,
                onCheckedChange = onFindProcessChange,
            )
            SettingsItem(
                title = stringResource(R.string.network_reload_kernel),
                summary = kernelReloadLabel(LocalContext.current, kernelReload),
                icon = TekitIcons.Kernel,
                trailing = {
                    TextButton(
                        onClick = onReload,
                        enabled = vpnState is VpnState.Running &&
                            kernelReload !is KernelReloadState.Running,
                    ) {
                        Text(stringResource(R.string.network_reload_action))
                    }
                },
            )
        }
    }
}

@Composable
private fun CompanionConnectionSection(
    statusSharing: PrimaryStatusSharing,
    companionConnected: Boolean,
    companionInstalled: Boolean,
    companionOperation: CompanionOperation?,
    daemonReady: Boolean,
    settingsBusy: Boolean,
    connecting: Boolean,
    onConnect: (PrimarySharingView) -> Unit,
    onSetup: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val sharing by produceState(PrimarySharingView.Unavailable, statusSharing, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                value = withContext(Dispatchers.IO) { statusSharing.view() }
                delay(1_000L)
            }
        }
    }
    SettingsSection(stringResource(R.string.status_sharing_title)) {
        CompanionConnectionStatus(companionConnected)
        CompanionInstallationStatus(companionInstalled)
        if (sharing == PrimarySharingView.Inactive) {
            LinkItem(
                title = stringResource(R.string.connect_companion_action),
                summary = stringResource(R.string.connect_companion_summary),
                enabled = !connecting && companionOperation == null,
                onClick = { onConnect(sharing) },
            )
        } else {
            LinkItem(
                title = stringResource(R.string.status_sharing_outgoing),
                summary = stringResource(sharing.connectionStatusLabel),
                enabled = !connecting,
                onClick = { context.startActivity(ProfileStatusSharingActivity.intent(context)) },
            )
        }
        if (!companionConnected) {
            CompanionSetupItem(
                installed = companionInstalled,
                operation = companionOperation,
                daemonReady = daemonReady,
                busy = settingsBusy || connecting,
                onSetup = onSetup,
            )
        }
    }
}

@Composable
private fun VpnSection(
    vpnEnabled: Boolean,
    vpnState: VpnState,
    onEnableVpn: () -> Unit,
    onOpenAdvanced: () -> Unit,
) {
    val readiness = localVpnReadiness(vpnEnabled)
    SettingsSection(stringResource(R.string.vpn_work_title)) {
        SettingsItem(
            title = stringResource(R.string.vpn_policy_title),
            summary = stringResource(readiness.label),
        )
        SettingsItem(
            title = stringResource(R.string.network_vpn_state),
            summary = if (vpnEnabled) null else stringResource(R.string.network_vpn_boot_reminder),
            trailing = { ValueText(vpnStatusText(vpnEnabled, vpnState)) },
        )
        VpnRecovery(vpnEnabled, readiness, onEnableVpn)
        if (vpnEnabled && vpnState !is VpnState.Starting && vpnState !is VpnState.Running) {
            SettingsItem(
                title = stringResource(R.string.network_vpn_start),
                trailing = {
                    TextButton(onClick = onEnableVpn) {
                        Text(
                            stringResource(
                                if (vpnState is VpnState.Failed) {
                                    R.string.network_vpn_retry
                                } else {
                                    R.string.network_vpn_start
                                },
                            ),
                        )
                    }
                },
            )
        }
        LinkItem(
            title = stringResource(R.string.network_advanced_title),
            icon = TekitIcons.Sliders,
            onClick = onOpenAdvanced,
        )
    }
}

@Composable
internal fun localVpnReadiness(wanted: Boolean?): ProfileVpnReadiness {
    val context = LocalContext.current
    val readiness by produceState(ProfileVpnReadiness.UNAVAILABLE, context, wanted) {
        val policy = ProfileVpnPolicy(context)
        while (true) {
            value = withContext(Dispatchers.IO) { policy.readiness(wanted) }
            delay(2_000)
        }
    }
    return readiness
}

@Composable
internal fun CompanionConnectionStatus(connected: Boolean) {
    SettingsItem(
        title = stringResource(R.string.companion_connection_status),
        summary = stringResource(
            if (connected) R.string.companion_connection_connected else R.string.companion_connection_disconnected,
        ),
    )
}

@Composable
private fun vpnStatusText(vpnEnabled: Boolean, vpnState: VpnState): String {
    val context = LocalContext.current
    return when {
        !vpnEnabled && (vpnState is VpnState.Starting || vpnState is VpnState.Running) ->
            stringResource(R.string.vpn_state_disabling)
        !vpnEnabled -> stringResource(R.string.vpn_state_disabled)
        else -> vpnStateLabel(context, vpnState)
    }
}

@Composable
private fun LocalPolicyValue(config: AppConfig) {
    val enabled = LocalPolicyToggle.entries.count { it.read(config.localPolicy) }
    ValueText(
        if (config.useLocalPolicy) {
            stringResource(R.string.local_policy_count, enabled, LocalPolicyToggle.entries.size)
        } else {
            stringResource(R.string.state_off)
        },
    )
}

/** The master switch of the local policy and, while it is on, the routes it answers. */
@Composable
internal fun LocalPolicyScreen(
    config: AppConfig,
    onUpdateConfig: ((AppConfig) -> AppConfig) -> Unit,
) {
    PageContent {
        SettingsSection(title = null) {
            SwitchItem(
                title = stringResource(R.string.local_policy_use),
                summary = stringResource(R.string.local_policy_summary),
                icon = TekitIcons.Policy,
                checked = config.useLocalPolicy,
                onCheckedChange = { checked -> onUpdateConfig { it.copy(useLocalPolicy = checked) } },
            )
        }
        if (config.useLocalPolicy) {
            SettingsSection(stringResource(R.string.local_policy_routes)) {
                LocalPolicyToggle.entries.forEach { toggle ->
                    SwitchItem(
                        title = stringResource(toggle.label),
                        checked = toggle.read(config.localPolicy),
                        onCheckedChange = { checked ->
                            onUpdateConfig { current ->
                                current.copy(localPolicy = toggle.write(current.localPolicy, checked))
                            }
                        },
                    )
                }
            }
        }
    }
}

/** The five routes the local policy answers; the rewriter reads them per request. */
private enum class LocalPolicyToggle(
    val label: Int,
    val read: (LocalPolicyConfig) -> Boolean,
    val write: (LocalPolicyConfig, Boolean) -> LocalPolicyConfig,
) {
    TEA_MANAGE(
        R.string.local_policy_tea_manage,
        { it.teaManage },
        { config, enabled -> config.copy(teaManage = enabled) },
    ),
    USER_STRATEGY(
        R.string.local_policy_user_strategy,
        { it.userStrategy },
        { config, enabled -> config.copy(userStrategy = enabled) },
    ),
    DEV_STRATEGY(
        R.string.local_policy_dev_strategy,
        { it.devStrategy },
        { config, enabled -> config.copy(devStrategy = enabled) },
    ),
    WOB_SITE(
        R.string.local_policy_wob_site,
        { it.wobSite },
        { config, enabled -> config.copy(wobSite = enabled) },
    ),
    APP_SITE(
        R.string.local_policy_app_site,
        { it.appSite },
        { config, enabled -> config.copy(appSite = enabled) },
    ),
}
