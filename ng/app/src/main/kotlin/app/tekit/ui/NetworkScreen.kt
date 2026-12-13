package app.tekit.ui

import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import app.tekit.R
import app.tekit.state.AppConfig
import app.tekit.state.LocalPolicyConfig
import app.tekit.vpn.KernelReloadState
import app.tekit.vpn.VpnState

/** The VPN, its kernel and what the VPN filters. */
@Composable
internal fun NetworkScreen(
    config: AppConfig,
    vpnState: VpnState,
    kernelReload: KernelReloadState,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onReload: () -> Unit,
    onOpenPanel: () -> Unit,
    onEditConfig: () -> Unit,
    onOpenLocalPolicy: () -> Unit,
    onFindProcessChange: (Boolean) -> Unit,
    onUpdateConfig: ((AppConfig) -> AppConfig) -> Unit,
) {
    val context = LocalContext.current
    PageContent(
        secondary = {
            SettingsSection(stringResource(R.string.network_filter_title)) {
                SwitchItem(
                    title = stringResource(R.string.network_block_telemetry),
                    summary = stringResource(R.string.network_block_telemetry_summary),
                    icon = TekitIcons.BlockTelemetry,
                    checked = config.blockTelemetry,
                    onCheckedChange = { checked ->
                        onUpdateConfig { it.copy(blockTelemetry = checked) }
                    },
                )
                LinkItem(
                    title = stringResource(R.string.local_policy_title),
                    summary = stringResource(R.string.local_policy_summary),
                    icon = TekitIcons.Policy,
                    onClick = onOpenLocalPolicy,
                    value = { LocalPolicyValue(config) },
                )
                SwitchItem(
                    title = stringResource(R.string.network_block_vpn_consent),
                    summary = stringResource(R.string.network_block_vpn_consent_summary),
                    icon = TekitIcons.BlockDialog,
                    checked = config.blockVpnConsent,
                    onCheckedChange = { checked ->
                        onUpdateConfig { it.copy(blockVpnConsent = checked) }
                    },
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
        VpnHero(vpnState = vpnState, onStart = onStart, onStop = onStop)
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
                summary = kernelReloadLabel(context, kernelReload),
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
private fun VpnHero(vpnState: VpnState, onStart: () -> Unit, onStop: () -> Unit) {
    val context = LocalContext.current
    val active = vpnState is VpnState.Starting || vpnState is VpnState.Running
    HeroCard(
        icon = TekitIcons.Vpn,
        title = stringResource(R.string.vpn_title),
        summary = vpnStateLabel(context, vpnState),
        tone = when {
            active -> HeroTone.Good
            vpnState is VpnState.Failed -> HeroTone.Problem
            else -> HeroTone.Neutral
        },
    ) {
        if (active) {
            Button(onClick = onStop) {
                ButtonIcon(TekitIcons.Stop)
                Text(stringResource(R.string.network_stop_vpn))
            }
        } else {
            Button(onClick = onStart) {
                ButtonIcon(TekitIcons.Play)
                Text(stringResource(R.string.network_start_vpn))
            }
        }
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
