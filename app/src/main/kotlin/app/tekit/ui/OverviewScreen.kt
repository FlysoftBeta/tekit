package app.tekit.ui

import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import app.tekit.ProductRuntime
import app.tekit.R
import app.tekit.protocol.PermissionSnapshot
import app.tekit.vpn.VpnState

/** The overall state with its one next step; an open [issue] adds the way to the status page. */
@Composable
internal fun OverviewScreen(
    snapshot: ProductRuntime.Snapshot,
    issue: StatusIssue?,
    vpnState: VpnState,
    onStartVpn: () -> Unit,
    onRepair: () -> Unit,
    onOpenStatus: () -> Unit,
) {
    PageContent {
        OverviewHero(
            issue = issue,
            vpnEnabled = snapshot.state.vpnWanted,
            vpnState = vpnState,
            onStartVpn = onStartVpn,
            onRepair = onRepair,
        )
        if (issue != null) {
            SettingsSection(title = null) { StatusLink(issue, onOpenStatus) }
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

/** The first thing that keeps tekit from working, in the order the user has to fix it. */
internal enum class StatusIssue { Daemon, Vpn, Permissions }

internal fun statusIssue(
    snapshot: ProductRuntime.Snapshot,
    vpnState: VpnState,
): StatusIssue? {
    val vpnEnabled = snapshot.state.vpnWanted
    return when {
        !snapshot.daemonConnected -> StatusIssue.Daemon
        vpnEnabled && vpnState !is VpnState.Running && vpnState !is VpnState.Starting ->
            StatusIssue.Vpn
        snapshot.permissions?.allGranted(vpnEnabled) == false -> StatusIssue.Permissions
        else -> null
    }
}

@Composable
private fun OverviewHero(
    issue: StatusIssue?,
    vpnEnabled: Boolean,
    vpnState: VpnState,
    onStartVpn: () -> Unit,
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
            title = stringResource(R.string.overview_daemon),
            summary = stringResource(R.string.overview_daemon_summary),
            tone = HeroTone.Problem,
        )
        StatusIssue.Vpn -> HeroCard(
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
        StatusIssue.Permissions -> HeroCard(
            icon = TekitIcons.Warning,
            title = stringResource(R.string.overview_permissions),
            summary = stringResource(R.string.overview_permissions_summary),
            tone = HeroTone.Problem,
        ) {
            HeroAction(R.string.permissions_repair, TekitIcons.Repair, onRepair)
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

/** The entry to the status page with the overall verdict. */
@Composable
internal fun StatusLink(issue: StatusIssue?, onClick: () -> Unit) {
    LinkItem(
        title = stringResource(R.string.status_title),
        summary = stringResource(R.string.status_summary),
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

private fun PermissionSnapshot.allGranted(vpnEnabled: Boolean): Boolean =
    accessibility && (!vpnEnabled || (vpnAppOp && alwaysOnVpn && lockdown))
