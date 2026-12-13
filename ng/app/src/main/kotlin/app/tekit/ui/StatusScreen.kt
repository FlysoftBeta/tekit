package app.tekit.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Accessibility
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.VpnKey
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import app.tekit.DaemonCommand
import app.tekit.ProductRuntime
import app.tekit.R
import app.tekit.protocol.DaemonStatus
import app.tekit.vpn.VpnState

/** Daemon, VPN, accessibility and engine mode at a glance, then the actions and details. */
@Composable
internal fun StatusScreen(
    snapshot: ProductRuntime.Snapshot,
    vpnState: VpnState,
    activationMessage: String?,
    activationRunning: Boolean,
    accessibilityConnected: Boolean,
    onActivate: () -> Unit,
    onRefresh: () -> Unit,
    onOpenAccessibility: () -> Unit,
    onRepair: () -> Unit,
) {
    val context = LocalContext.current
    val version = remember(context) { appVersion(context) }
    val vpnActive = vpnState is VpnState.Running || vpnState is VpnState.Starting
    val working = snapshot.daemonConnected && vpnActive && accessibilityConnected
    SettingsPage {
        StatusHero(
            working = working,
            daemonConnected = snapshot.daemonConnected,
            vpnState = vpnState,
            accessibilityConnected = accessibilityConnected,
            activationRunning = activationRunning,
            activationMessage = activationMessage,
        )
        ActivationSection(
            snapshot = snapshot,
            activationMessage = activationMessage,
            activationRunning = activationRunning,
            accessibilityConnected = accessibilityConnected,
            onActivate = onActivate,
            onRefresh = onRefresh,
            onOpenAccessibility = onOpenAccessibility,
            onRepair = onRepair,
        )
        PermissionsSection(snapshot)
        EnvironmentSection(snapshot, snapshot.daemonStatus, version)
        SettingsSection(stringResource(R.string.status_last_error)) {
            row {
                Text(
                    text = snapshot.lastError ?: stringResource(R.string.status_none),
                    color = if (snapshot.lastError == null) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.error
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(horizontal = Spacing.Medium, vertical = Spacing.Medium),
                )
            }
        }
    }
}

@Composable
private fun StatusHero(
    working: Boolean,
    daemonConnected: Boolean,
    vpnState: VpnState,
    accessibilityConnected: Boolean,
    activationRunning: Boolean,
    activationMessage: String?,
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val container = if (working) colors.primaryContainer else colors.errorContainer
    val content = if (working) colors.onPrimaryContainer else colors.onErrorContainer
    val engine = when {
        activationRunning -> stringResource(R.string.status_engine_running)
        activationMessage != null -> activationMessage
        else -> stringResource(R.string.status_engine_idle)
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(containerColor = container, contentColor = content),
    ) {
        Column(
            modifier = Modifier.padding(Spacing.Large),
            verticalArrangement = Arrangement.spacedBy(Spacing.Small),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Outlined.Security,
                    contentDescription = null,
                    modifier = Modifier.size(Spacing.IconLarge),
                )
                Spacer(Modifier.width(Spacing.Medium))
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.XSmall)) {
                    Text(
                        text = stringResource(R.string.status_brand),
                        style = MaterialTheme.typography.labelLarge,
                    )
                    Text(
                        text = stringResource(
                            if (working) R.string.status_working else R.string.status_abnormal,
                        ),
                        style = MaterialTheme.typography.headlineSmall,
                    )
                }
            }
            HorizontalDivider(
                modifier = Modifier.padding(vertical = Spacing.Small),
                color = LocalContentColor.current.copy(alpha = 0.2f),
            )
            HeroRow(
                icon = Icons.Outlined.Dns,
                label = stringResource(R.string.status_daemon),
                value = stringResource(
                    if (daemonConnected) {
                        R.string.status_daemon_connected
                    } else {
                        R.string.status_daemon_disconnected
                    },
                ),
            )
            HeroRow(
                icon = Icons.Outlined.VpnKey,
                label = stringResource(R.string.status_vpn),
                value = vpnStateLabel(context, vpnState),
            )
            HeroRow(
                icon = Icons.Outlined.Accessibility,
                label = stringResource(R.string.status_accessibility),
                value = stringResource(
                    if (accessibilityConnected) {
                        R.string.status_activation_connected
                    } else {
                        R.string.status_activation_disconnected
                    },
                ),
            )
            HeroRow(
                icon = Icons.Outlined.Build,
                label = stringResource(R.string.status_engine_mode),
                value = engine,
            )
        }
    }
}

@Composable
private fun HeroRow(icon: ImageVector, label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.Small),
    ) {
        Icon(imageVector = icon, contentDescription = null, modifier = Modifier.size(Spacing.IconMedium))
        Text(
            text = label,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
        )
        Text(
            text = value,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.labelLarge,
            textAlign = TextAlign.End,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun PermissionsSection(snapshot: ProductRuntime.Snapshot) {
    val permissions = snapshot.permissions
    val title = stringResource(R.string.status_permissions_title)
    val accessibilityTitle = stringResource(R.string.status_permission_accessibility)
    val accessibilitySummary = stringResource(R.string.status_permission_accessibility_summary)
    val vpnAppOpTitle = stringResource(R.string.status_permission_vpn_appop)
    val alwaysOnTitle = stringResource(R.string.status_permission_always_on)
    val lockdownTitle = stringResource(R.string.status_permission_lockdown)
    val waiting = stringResource(
        if (snapshot.daemonConnected) {
            R.string.status_permissions_waiting
        } else {
            R.string.status_permissions_connect
        },
    )
    SettingsSection(title) {
        item(
            title = accessibilityTitle,
            summary = accessibilitySummary,
            leading = { PermissionIcon(Icons.Outlined.Accessibility) },
            trailing = { StatusValue(permissions?.accessibility) },
        )
        item(
            title = vpnAppOpTitle,
            leading = { PermissionIcon(Icons.Outlined.VpnKey) },
            trailing = { StatusValue(permissions?.vpnAppOp) },
        )
        item(
            title = alwaysOnTitle,
            leading = { PermissionIcon(Icons.Outlined.Public) },
            trailing = { StatusValue(permissions?.alwaysOnVpn) },
        )
        item(
            title = lockdownTitle,
            leading = { PermissionIcon(Icons.Outlined.Lock) },
            trailing = { StatusValue(permissions?.lockdown) },
        )
        if (permissions == null) {
            row {
                Text(
                    text = waiting,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = Spacing.Medium, vertical = Spacing.Medium),
                )
            }
        }
    }
}

@Composable
private fun PermissionIcon(icon: ImageVector) {
    Icon(
        imageVector = icon,
        contentDescription = null,
        modifier = Modifier.size(Spacing.IconMedium),
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun ActivationSection(
    snapshot: ProductRuntime.Snapshot,
    activationMessage: String?,
    activationRunning: Boolean,
    accessibilityConnected: Boolean,
    onActivate: () -> Unit,
    onRefresh: () -> Unit,
    onOpenAccessibility: () -> Unit,
    onRepair: () -> Unit,
) {
    val title = stringResource(R.string.status_activation_title)
    val serviceTitle = stringResource(R.string.status_activation_service)
    val connectedText = stringResource(R.string.status_activation_connected)
    val disconnectedText = stringResource(R.string.status_activation_disconnected)
    val autoTitle = stringResource(R.string.status_auto_activation)
    val autoSummary = stringResource(R.string.status_auto_activation_summary)
    val autoOn = stringResource(R.string.status_auto_on)
    val autoOff = stringResource(R.string.status_auto_off)
    val stateText = stringResource(
        R.string.status_activation_state,
        activationMessage ?: stringResource(R.string.status_engine_idle),
    )
    val manualTitle = stringResource(R.string.status_manual_title)
    val command = DaemonCommand.command()
    val scriptText = stringResource(R.string.status_manual_script, DaemonCommand.SCRIPT_PATH)
    val activateText = stringResource(R.string.status_activate)
    val refreshText = stringResource(R.string.action_refresh)
    val repairText = stringResource(R.string.status_repair)
    val openAccessibilityText = stringResource(R.string.status_open_accessibility)
    SettingsSection(title) {
        item(
            title = serviceTitle,
            summary = if (accessibilityConnected) connectedText else disconnectedText,
            leading = { PermissionIcon(Icons.Outlined.Accessibility) },
            trailing = {
                StatusValue(
                    granted = accessibilityConnected,
                    grantedText = connectedText,
                    missingText = disconnectedText,
                )
            },
        )
        item(
            title = autoTitle,
            summary = autoSummary,
            leading = { PermissionIcon(Icons.Outlined.Build) },
            trailing = {
                StatusValue(
                    granted = snapshot.state.config.autoActivation,
                    grantedText = autoOn,
                    missingText = autoOff,
                )
            },
        )
        row {
            Column(
                modifier = Modifier.padding(horizontal = Spacing.Medium, vertical = Spacing.Small),
                verticalArrangement = Arrangement.spacedBy(Spacing.Small),
            ) {
                if (activationRunning) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                Text(
                    text = stateText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FilledTonalButton(
                    onClick = onActivate,
                    enabled = !snapshot.daemonConnected && !activationRunning,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    ButtonIcon(Icons.Outlined.PlayArrow)
                    Text(activateText)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(Spacing.Small)) {
                    OutlinedButton(
                        onClick = onRefresh,
                        modifier = Modifier.weight(1f),
                    ) {
                        ButtonIcon(Icons.Outlined.Refresh)
                        Text(refreshText)
                    }
                    OutlinedButton(
                        onClick = onRepair,
                        enabled = snapshot.daemonConnected,
                        modifier = Modifier.weight(1f),
                    ) {
                        ButtonIcon(Icons.Outlined.Build)
                        Text(repairText)
                    }
                }
                TextButton(
                    onClick = onOpenAccessibility,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    ButtonIcon(Icons.AutoMirrored.Outlined.OpenInNew)
                    Text(openAccessibilityText)
                }
                Text(
                    text = manualTitle,
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.padding(top = Spacing.Small),
                )
                SelectionContainer {
                    Text(
                        text = command,
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Text(
                    text = scriptText,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun EnvironmentSection(
    snapshot: ProductRuntime.Snapshot,
    status: DaemonStatus?,
    appVersion: String,
) {
    SectionCard(title = stringResource(R.string.status_environment)) {
        if (status == null) {
            Text(
                text = stringResource(R.string.status_no_daemon),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        } else {
            DetailRow(
                label = stringResource(R.string.status_version),
                value = status.daemonVersionCode.toString(),
            )
            DetailRow(
                label = stringResource(R.string.status_protocol),
                value = status.protocolVersion.toString(),
            )
            DetailRow(label = stringResource(R.string.status_pid), value = status.pid.toString())
            DetailRow(label = stringResource(R.string.status_uid), value = status.uid.toString())
            DetailRow(
                label = stringResource(R.string.status_daemon_state),
                value = status.state.name,
            )
            DetailRow(label = stringResource(R.string.status_app_version), value = appVersion)
        }
        Text(
            text = snapshot.statusText,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
        status?.lastError?.let { lastError ->
            Text(
                text = lastError,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun ButtonIcon(icon: ImageVector) {
    Icon(
        imageVector = icon,
        contentDescription = null,
        modifier = Modifier.size(Spacing.IconSmall),
    )
    Spacer(Modifier.width(Spacing.Small))
}
