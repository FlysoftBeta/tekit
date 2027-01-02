package app.tekit.ui

import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import app.tekit.ProductRuntime
import app.tekit.R
import app.tekit.protocol.PermissionSnapshot
import app.tekit.protocol.SprdStartupStatus
import app.tekit.vpn.VpnState

/** The overall state with its one next step; an open [issue] adds the way to the status page. */
@Composable
internal fun OverviewScreen(
    snapshot: ProductRuntime.Snapshot,
    issue: StatusIssue?,
    activation: ActivationUi,
    onActivate: () -> Unit,
    onRepair: () -> Unit,
    onOpenAccessibility: () -> Unit,
    onOpenStatus: () -> Unit,
    onOpenGuide: () -> Unit,
) {
    PageContent {
        OverviewHero(
            issue = issue,
            activation = activation,
            onActivate = onActivate,
            onRepair = onRepair,
            onOpenAccessibility = onOpenAccessibility,
        )
        SettingsSection(title = null) {
            LinkItem(
                title = stringResource(R.string.guide_title),
                summary = stringResource(R.string.guide_overview_summary),
                icon = TekitIcons.Info,
                onClick = onOpenGuide,
            )
            if (issue != null) StatusLink(issue, onOpenStatus)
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

/** What the activation controller last published, as the pages show it. */
internal data class ActivationUi(
    val message: String?,
    val running: Boolean,
    val serviceConnected: Boolean,
)

/** The first thing that keeps tekit from working, in the order the user has to fix it. */
internal enum class StatusIssue { Daemon, Vpn, Permissions, Accessibility, SprdStartup }

internal fun statusIssue(
    snapshot: ProductRuntime.Snapshot,
    vpnState: VpnState,
    accessibilityConnected: Boolean,
    sprdStartup: SprdStartupStatus?,
): StatusIssue? {
    return when {
        !snapshot.daemonConnected -> StatusIssue.Daemon
        vpnState !is VpnState.Running && vpnState !is VpnState.Starting ->
            StatusIssue.Vpn
        snapshot.permissions?.allGranted() == false -> StatusIssue.Permissions
        !accessibilityConnected -> StatusIssue.Accessibility
        sprdStartup?.let {
            it.autoLaunch == false || it.secondaryLaunch == false || it.lockscreenCleanupExempt == false
        } == true -> StatusIssue.SprdStartup
        else -> null
    }
}

@Composable
private fun OverviewHero(
    issue: StatusIssue?,
    activation: ActivationUi,
    onActivate: () -> Unit,
    onRepair: () -> Unit,
    onOpenAccessibility: () -> Unit,
) {
    when (issue) {
        null -> HeroCard(
            icon = TekitIcons.ShieldCheck,
            title = stringResource(R.string.overview_ok),
            summary = stringResource(R.string.overview_ok_summary),
            tone = HeroTone.Good,
        )
        StatusIssue.Daemon -> HeroCard(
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
        StatusIssue.Vpn -> HeroCard(
            icon = TekitIcons.Warning,
            title = stringResource(R.string.overview_vpn),
            summary = stringResource(R.string.overview_vpn_summary),
            tone = HeroTone.Problem,
        )
        StatusIssue.Permissions -> HeroCard(
            icon = TekitIcons.Warning,
            title = stringResource(R.string.overview_permissions),
            summary = stringResource(R.string.overview_permissions_summary),
            tone = HeroTone.Problem,
        ) {
            HeroAction(R.string.permissions_repair, TekitIcons.Repair, onRepair)
        }
        StatusIssue.Accessibility -> HeroCard(
            icon = TekitIcons.Warning,
            title = stringResource(R.string.overview_accessibility),
            tone = HeroTone.Problem,
        ) {
            HeroAction(
                label = R.string.accessibility_open_settings,
                icon = TekitIcons.OpenExternal,
                onClick = onOpenAccessibility,
            )
        }
        StatusIssue.SprdStartup -> HeroCard(
            icon = TekitIcons.Warning,
            title = stringResource(R.string.overview_sprd_startup),
            summary = stringResource(R.string.overview_sprd_startup_summary),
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
internal fun StatusLink(issue: StatusIssue?, onClick: () -> Unit) {
    LinkItem(
        title = stringResource(R.string.status_title),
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

private fun PermissionSnapshot.allGranted(): Boolean =
    accessibility && vpnAppOp && alwaysOnVpn && lockdown
