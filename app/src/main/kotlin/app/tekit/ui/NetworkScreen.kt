package app.tekit.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.tekit.primary.mdm.BootNetworkProbe
import app.tekit.primary.mdm.BootNetworkState
import app.tekit.R
import app.tekit.sharing.PrimarySharingView
import app.tekit.sharing.PrimaryStatusSharing
import app.tekit.sharing.ProfileStatusSharingActivity
import app.tekit.vpn.ProfileVpnPolicy
import app.tekit.vpn.ProfileVpnReadiness
import app.tekit.state.AppConfig
import app.tekit.state.LocalPolicyConfig
import app.tekit.vpn.CrossProfileVpnState
import app.tekit.vpn.KernelReloadState
import app.tekit.vpn.VpnState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** The VPN master switch, its kernel and what the VPN filters. */
@Composable
internal fun NetworkScreen(
    config: AppConfig,
    vpnEnabled: Boolean,
    vpnState: VpnState,
    kernelReload: KernelReloadState,
    vpnSession: CrossProfileVpnState,
    onEnableVpn: () -> Unit,
    onDisableVpn: () -> Unit,
    connectingCompanion: Boolean,
    onConnectCompanion: (PrimarySharingView) -> Unit,
    onReload: () -> Unit,
    onOpenPanel: () -> Unit,
    onEditConfig: () -> Unit,
    onOpenLocalPolicy: () -> Unit,
    onFindProcessChange: (Boolean) -> Unit,
    onUpdateConfig: ((AppConfig) -> AppConfig) -> Unit,
) {
    var showDisable by remember { mutableStateOf(false) }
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
            onRequestDisable = { showDisable = true },
        )
        CompanionConnectionSection(vpnSession, connectingCompanion, onConnectCompanion)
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
    if (showDisable) {
        DisableVpnDialog(
            onConfirm = {
                showDisable = false
                onDisableVpn()
            },
            onDismiss = { showDisable = false },
        )
    }
}

@Composable
private fun CompanionConnectionSection(
    vpnSession: CrossProfileVpnState,
    connecting: Boolean,
    onConnect: (PrimarySharingView) -> Unit,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val sharing by produceState(PrimarySharingView.Unavailable, context, lifecycle) {
        val connection = PrimaryStatusSharing(context.applicationContext)
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                value = withContext(Dispatchers.IO) { connection.view() }
                delay(1_000L)
            }
        }
    }
    SettingsSection(stringResource(R.string.status_sharing_title)) {
        CompanionConnectionStatus(vpnSession)
        if (sharing == PrimarySharingView.Inactive) {
            LinkItem(
                title = stringResource(R.string.connect_companion_action),
                summary = stringResource(R.string.connect_companion_summary),
                enabled = !connecting,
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
    }
}

/** The master switch, the live state and the retry entry when the wanted VPN is not running. */
@Composable
private fun VpnSection(
    vpnEnabled: Boolean,
    vpnState: VpnState,
    onEnableVpn: () -> Unit,
    onRequestDisable: () -> Unit,
) {
    val readiness = localVpnReadiness(vpnEnabled)
    SettingsSection(stringResource(R.string.vpn_work_title)) {
        SettingsItem(
            title = stringResource(R.string.vpn_policy_title),
            summary = stringResource(readiness.label),
        )
        SwitchItem(
            title = stringResource(R.string.network_vpn_switch),
            summary = stringResource(
                when {
                    vpnEnabled -> R.string.network_vpn_summary
                    else -> R.string.network_vpn_disabled_summary
                },
            ),
            icon = TekitIcons.Vpn,
            checked = vpnEnabled,
            onCheckedChange = { checked ->
                if (checked) onEnableVpn() else onRequestDisable()
            },
        )
        SettingsItem(
            title = stringResource(R.string.network_vpn_state),
            trailing = { ValueText(vpnStatusText(vpnEnabled, vpnState)) },
        )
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
internal fun CompanionConnectionStatus(session: CrossProfileVpnState) {
    SettingsItem(
        title = stringResource(R.string.companion_connection_status),
        summary = stringResource(
            when (session) {
                CrossProfileVpnState.Disconnected -> R.string.companion_connection_disconnected
                CrossProfileVpnState.Connecting -> R.string.companion_connection_connecting
                CrossProfileVpnState.Connected -> R.string.companion_connection_connected
            },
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

/**
 * The warning shown before the intent goes off. The confirm waits for the boot network to identify
 * itself and for a fixed countdown.
 */
@Composable
private fun DisableVpnDialog(
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val probe = remember { BootNetworkProbe() }
    val bootState by produceState<BootNetworkState?>(initialValue = null, probe) {
        while (true) {
            value = probe.probe()
            delay(PROBE_INTERVAL_MS)
        }
    }
    var seconds by remember { mutableStateOf(COUNTDOWN_SECONDS) }
    LaunchedEffect(Unit) {
        while (seconds > 0) {
            delay(1_000L)
            seconds -= 1
        }
    }
    val bootColor = when (bootState) {
        BootNetworkState.Connected -> BootConnected
        BootNetworkState.Disconnected -> MaterialTheme.colorScheme.error
        else -> BootUncertain
    }
    val bootLabel = when (bootState) {
        BootNetworkState.Connected -> stringResource(R.string.boot_network_connected)
        BootNetworkState.Disconnected -> stringResource(R.string.boot_network_disconnected)
        BootNetworkState.Uncertain -> stringResource(R.string.boot_network_uncertain)
        null -> stringResource(R.string.boot_network_probing)
    }
    val canConfirm =
        seconds == 0 && bootState == BootNetworkState.Connected
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.vpn_disable_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.Small)) {
                Text(stringResource(R.string.vpn_disable_text))
                Text(stringResource(R.string.boot_network_line, bootLabel), color = bootColor)
                if (bootState != BootNetworkState.Connected) {
                    Hint(stringResource(R.string.vpn_disable_boot_required))
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm, enabled = canConfirm) {
                Text(
                    if (seconds > 0) {
                        stringResource(R.string.vpn_disable_confirm_countdown, seconds)
                    } else {
                        stringResource(R.string.vpn_disable_confirm)
                    },
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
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

private const val COUNTDOWN_SECONDS = 10
private const val PROBE_INTERVAL_MS = 3_000L
private val BootConnected = Color(0xFF2E7D32)
private val BootUncertain = Color(0xFFF9A825)
