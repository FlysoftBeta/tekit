package app.tekit.ui

import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import app.tekit.ProductRuntime
import app.tekit.R
import app.tekit.vpn.VpnState

/** The overall state with its one next step, and the state rows leading to their own pages. */
@Composable
internal fun OverviewScreen(
    snapshot: ProductRuntime.Snapshot,
    vpnState: VpnState,
    activation: ActivationUi,
    onActivate: () -> Unit,
    onStartVpn: () -> Unit,
    onRepair: () -> Unit,
    onOpenAccessibility: () -> Unit,
    onOpenDaemon: () -> Unit,
    onOpenPermissions: () -> Unit,
    onOpenNetwork: () -> Unit,
) {
    PageContent(
        secondary = {
            SettingsSection(stringResource(R.string.overview_components)) {
                LinkItem(
                    title = stringResource(R.string.daemon_title),
                    summary = stringResource(R.string.daemon_summary),
                    icon = TekitIcons.Daemon,
                    onClick = onOpenDaemon,
                    value = {
                        StatusValue(
                            ok = snapshot.daemonConnected,
                            okText = stringResource(R.string.state_connected),
                            problemText = stringResource(R.string.state_disconnected),
                        )
                    },
                )
                LinkItem(
                    title = stringResource(R.string.vpn_title),
                    summary = stringResource(R.string.vpn_summary),
                    icon = TekitIcons.Vpn,
                    onClick = onOpenNetwork,
                    value = { VpnStateValue(vpnState) },
                )
                LinkItem(
                    title = stringResource(R.string.permissions_title),
                    summary = stringResource(R.string.permissions_summary),
                    icon = TekitIcons.Lock,
                    onClick = onOpenPermissions,
                    value = { PermissionsValue(snapshot.permissions) },
                )
                LinkItem(
                    title = stringResource(R.string.activation_service),
                    summary = stringResource(R.string.activation_service_summary),
                    icon = TekitIcons.Accessibility,
                    onClick = onOpenAccessibility,
                    value = {
                        StatusValue(
                            ok = activation.serviceConnected,
                            okText = stringResource(R.string.state_connected),
                            problemText = stringResource(R.string.state_disconnected),
                        )
                    },
                )
            }
        },
    ) {
        OverviewHero(
            issue = overviewIssue(snapshot, vpnState, activation.serviceConnected),
            vpnState = vpnState,
            activation = activation,
            onActivate = onActivate,
            onStartVpn = onStartVpn,
            onRepair = onRepair,
            onOpenAccessibility = onOpenAccessibility,
        )
        val errors = listOfNotNull(snapshot.lastError, snapshot.daemonStatus?.lastError).distinct()
        if (errors.isNotEmpty()) {
            SettingsSection(stringResource(R.string.overview_last_error)) {
                errors.forEach { message ->
                    SectionRow {
                        Text(
                            text = message,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }
        }
    }
}

/** What the activation controller last published, as the pages show it. */
internal data class ActivationUi(
    val message: String?,
    val running: Boolean,
    val serviceConnected: Boolean,
)

/** The first thing that keeps tekit from working, in the order the user has to fix it. */
internal enum class OverviewIssue { Daemon, Vpn, Permissions, Accessibility }

private fun overviewIssue(
    snapshot: ProductRuntime.Snapshot,
    vpnState: VpnState,
    accessibilityConnected: Boolean,
): OverviewIssue? =
    when {
        !snapshot.daemonConnected -> OverviewIssue.Daemon
        vpnState !is VpnState.Running && vpnState !is VpnState.Starting -> OverviewIssue.Vpn
        snapshot.permissions?.let { it.grantedCount < PERMISSION_COUNT } == true ->
            OverviewIssue.Permissions
        !accessibilityConnected -> OverviewIssue.Accessibility
        else -> null
    }

@Composable
private fun OverviewHero(
    issue: OverviewIssue?,
    vpnState: VpnState,
    activation: ActivationUi,
    onActivate: () -> Unit,
    onStartVpn: () -> Unit,
    onRepair: () -> Unit,
    onOpenAccessibility: () -> Unit,
) {
    val context = LocalContext.current
    when (issue) {
        null -> HeroCard(
            icon = TekitIcons.ShieldCheck,
            title = stringResource(R.string.overview_ok),
            summary = stringResource(R.string.overview_ok_summary),
            tone = HeroTone.Good,
        )
        OverviewIssue.Daemon -> HeroCard(
            icon = TekitIcons.Warning,
            title = stringResource(R.string.overview_daemon),
            summary = activation.message ?: stringResource(R.string.overview_daemon_summary),
            tone = HeroTone.Problem,
        ) {
            if (activation.running) {
                LinearProgressIndicator()
            } else {
                HeroAction(R.string.activation_start, TekitIcons.Bolt, onActivate)
            }
        }
        OverviewIssue.Vpn -> HeroCard(
            icon = TekitIcons.Warning,
            title = stringResource(R.string.overview_vpn),
            summary = if (vpnState is VpnState.Failed) {
                vpnStateLabel(context, vpnState)
            } else {
                stringResource(R.string.overview_vpn_summary)
            },
            tone = HeroTone.Problem,
        ) {
            HeroAction(R.string.network_start_vpn, TekitIcons.Play, onStartVpn)
        }
        OverviewIssue.Permissions -> HeroCard(
            icon = TekitIcons.Warning,
            title = stringResource(R.string.overview_permissions),
            summary = stringResource(R.string.overview_permissions_summary),
            tone = HeroTone.Problem,
        ) {
            HeroAction(R.string.permissions_repair, TekitIcons.Repair, onRepair)
        }
        OverviewIssue.Accessibility -> HeroCard(
            icon = TekitIcons.Warning,
            title = stringResource(R.string.overview_accessibility),
            summary = stringResource(R.string.overview_accessibility_summary),
            tone = HeroTone.Problem,
        ) {
            HeroAction(
                label = R.string.accessibility_open_settings,
                icon = TekitIcons.OpenExternal,
                onClick = onOpenAccessibility,
            )
        }
    }
}

@Composable
private fun HeroAction(
    label: Int,
    icon: ImageVector,
    onClick: () -> Unit,
) {
    Button(onClick = onClick) {
        ButtonIcon(icon)
        Text(stringResource(label))
    }
}

@Composable
private fun VpnStateValue(state: VpnState) {
    val context = LocalContext.current
    StatusValue(
        ok = when (state) {
            is VpnState.Running -> true
            VpnState.Starting -> null
            VpnState.Stopped, is VpnState.Failed -> false
        },
        okText = vpnStateLabel(context, state),
        problemText = stringResource(
            if (state is VpnState.Failed) R.string.vpn_state_failed_short else R.string.vpn_state_stopped,
        ),
        unknownText = vpnStateLabel(context, state),
    )
}
