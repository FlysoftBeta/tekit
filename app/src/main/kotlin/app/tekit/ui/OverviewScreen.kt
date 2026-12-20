package app.tekit.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import app.tekit.primary.PrimarySnapshot
import app.tekit.R
import app.tekit.vpn.VpnStartupPolicy
import app.tekit.vpn.VpnState

/** The overall state with its one next step; an open [issue] adds the way to the status page. */
@Composable
internal fun OverviewScreen(
    snapshot: PrimarySnapshot,
    issue: StatusIssue?,
    vpnState: VpnState,
    onRetryVpn: () -> Unit,
    onOpenNetwork: () -> Unit,
    onRepair: () -> Unit,
    onOpenStatus: () -> Unit,
) {
    PageContent {
        OverviewHero(
            issue = issue,
            vpnEnabled = snapshot.state.vpnWanted,
            vpnState = vpnState,
            onRetryVpn = onRetryVpn,
            onOpenNetwork = onOpenNetwork,
            onRepair = onRepair,
        )
        if (issue != null) {
            SettingsSection(title = null) {
                StatusLink(
                    issue = issue,
                    onClick = onOpenStatus,
                    summary = if (issue == StatusIssue.Vpn && !snapshot.daemonReady) {
                        R.string.status_daemon_off
                    } else {
                        R.string.status_summary
                    },
                )
            }
        }
        val errors = listOfNotNull(snapshot.lastError, snapshot.daemonStatus?.lastError).distinct()
        if (errors.isNotEmpty()) {
            SettingsSection(stringResource(R.string.overview_last_error)) {
                errors.forEach { message ->
                    SectionRow {
                        SelectionContainer {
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
}

/** The issue shown in the overview hero. */
internal enum class StatusIssue { Vpn, Daemon, AccessibilityConfiguration, AccessibilityBinding }

internal fun statusIssue(
    snapshot: PrimarySnapshot,
    vpnState: VpnState,
    accessibilityConnected: Boolean?,
): StatusIssue? {
    return when {
        snapshot.state.vpnWanted && !VpnStartupPolicy.isLive(vpnState) -> StatusIssue.Vpn
        !snapshot.daemonReady -> StatusIssue.Daemon
        !snapshot.state.companionInstalled || accessibilityConnected == true -> null
        snapshot.permissions?.accessibility == false -> StatusIssue.AccessibilityConfiguration
        accessibilityConnected == false -> StatusIssue.AccessibilityBinding
        else -> null
    }
}

@Composable
private fun OverviewHero(
    issue: StatusIssue?,
    vpnEnabled: Boolean,
    vpnState: VpnState,
    onRetryVpn: () -> Unit,
    onOpenNetwork: () -> Unit,
    onRepair: () -> Unit,
) {
    val context = LocalContext.current
    when (issue) {
        null -> HeroCard(
            icon = TekitIcons.ShieldCheck,
            title = stringResource(R.string.overview_ok),
            summary = stringResource(
                if (vpnEnabled) {
                    R.string.overview_ok_summary
                } else {
                    R.string.overview_ok_summary_vpn_off
                },
            ),
            tone = HeroTone.Good,
        )
        StatusIssue.Daemon -> HeroCard(
            icon = TekitIcons.Warning,
            title = stringResource(R.string.status_daemon_off),
            summary = stringResource(R.string.overview_daemon_summary),
            tone = HeroTone.Problem,
        )
        StatusIssue.Vpn -> {
            val readiness = localVpnReadiness(vpnEnabled)
            val canRetry = canRetryPrimaryVpn(vpnEnabled, readiness, vpnState)
            HeroCard(
                icon = TekitIcons.Warning,
                title = stringResource(R.string.overview_vpn),
                summary = when {
                    !canRetry -> stringResource(readiness.label)
                    vpnState is VpnState.Failed -> vpnStateLabel(context, vpnState)
                    else -> stringResource(R.string.overview_vpn_summary)
                },
                tone = HeroTone.Problem,
            ) {
                if (canRetry) {
                    HeroAction(
                        label = if (vpnState is VpnState.Failed) {
                            R.string.network_vpn_retry
                        } else {
                            R.string.network_start_vpn
                        },
                        icon = TekitIcons.Play,
                        onClick = onRetryVpn,
                    )
                } else {
                    HeroAction(R.string.vpn_connection, TekitIcons.Vpn, onOpenNetwork)
                }
            }
        }
        StatusIssue.AccessibilityConfiguration -> HeroCard(
            icon = TekitIcons.Warning,
            title = stringResource(R.string.overview_accessibility),
            summary = stringResource(R.string.permission_accessibility_repair_summary),
            tone = HeroTone.Problem,
        ) {
            HeroAction(R.string.permission_accessibility_repair, TekitIcons.Repair, onRepair)
        }
        StatusIssue.AccessibilityBinding -> HeroCard(
            icon = TekitIcons.Warning,
            title = stringResource(R.string.overview_accessibility_unbound),
            summary = stringResource(R.string.overview_accessibility_unbound_summary),
            tone = HeroTone.Problem,
        )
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

/** The entry to the status page with the overall verdict. */
@Composable
internal fun StatusLink(
    issue: StatusIssue?,
    onClick: () -> Unit,
    @StringRes summary: Int = R.string.status_summary,
) {
    LinkItem(
        title = stringResource(R.string.status_title),
        summary = stringResource(summary),
        icon = TekitIcons.Daemon,
        onClick = onClick,
        value = {
            StatusValue(
                ok = issue == null,
                okText = stringResource(R.string.status_ok),
                problemText = stringResource(R.string.status_problem),
            )
        },
    )
}
