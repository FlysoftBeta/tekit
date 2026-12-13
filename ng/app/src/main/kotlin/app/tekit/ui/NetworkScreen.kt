package app.tekit.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.RestartAlt
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.VpnKey
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import app.tekit.R
import app.tekit.vpn.KernelReloadState
import app.tekit.vpn.VpnState

/** VPN state, the running controller/secret pair and the kernel/panel entries. */
@Composable
internal fun NetworkScreen(
    vpnState: VpnState,
    kernelReload: KernelReloadState,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onReload: () -> Unit,
    onOpenPanel: () -> Unit,
    onEditConfig: () -> Unit,
) {
    val context = LocalContext.current
    val active = vpnState is VpnState.Starting || vpnState is VpnState.Running
    SettingsPage {
        VpnHero(
            vpnState = vpnState,
            active = active,
            onStart = onStart,
            onStop = onStop,
        )
        if (vpnState is VpnState.Running) {
            SectionCard(title = stringResource(R.string.network_connection_title)) {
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
        SectionCard(title = stringResource(R.string.network_actions_title)) {
            FilledTonalButton(
                onClick = onOpenPanel,
                enabled = active,
                modifier = Modifier.fillMaxWidth(),
            ) {
                ActionIcon(Icons.AutoMirrored.Outlined.OpenInNew)
                Text(stringResource(R.string.proxy_panel))
            }
            OutlinedButton(
                onClick = onEditConfig,
                modifier = Modifier.fillMaxWidth(),
            ) {
                ActionIcon(Icons.Outlined.Edit)
                Text(stringResource(R.string.proxy_edit_config))
            }
        }
        SectionCard(title = stringResource(R.string.network_kernel_title)) {
            Text(
                text = kernelReloadLabel(context, kernelReload),
                style = MaterialTheme.typography.bodyMedium,
            )
            OutlinedButton(
                onClick = onReload,
                enabled = vpnState is VpnState.Running && kernelReload !is KernelReloadState.Running,
                modifier = Modifier.fillMaxWidth(),
            ) {
                ActionIcon(Icons.Outlined.RestartAlt)
                Text(stringResource(R.string.network_reload_kernel))
            }
        }
    }
}

@Composable
private fun VpnHero(
    vpnState: VpnState,
    active: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val failed = vpnState is VpnState.Failed
    val container = when {
        failed -> colors.errorContainer
        active -> colors.primaryContainer
        else -> colors.surfaceContainerHigh
    }
    val content = when {
        failed -> colors.onErrorContainer
        active -> colors.onPrimaryContainer
        else -> colors.onSurface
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
                    imageVector = Icons.Outlined.VpnKey,
                    contentDescription = null,
                    modifier = Modifier.size(Spacing.IconLarge),
                )
                Spacer(Modifier.width(Spacing.Medium))
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.XSmall)) {
                    Text(
                        text = stringResource(R.string.status_vpn),
                        style = MaterialTheme.typography.labelLarge,
                    )
                    Text(
                        text = vpnStateLabel(context, vpnState),
                        style = MaterialTheme.typography.headlineSmall,
                    )
                }
            }
            Text(
                text = stringResource(R.string.network_consent_hint),
                style = MaterialTheme.typography.bodySmall,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.Small)) {
                FilledTonalButton(
                    onClick = onStart,
                    enabled = !active,
                    modifier = Modifier.weight(1f),
                ) {
                    ActionIcon(Icons.Outlined.PlayArrow, useContentColor = true)
                    Text(stringResource(R.string.network_start_vpn))
                }
                OutlinedButton(
                    onClick = onStop,
                    enabled = active,
                    modifier = Modifier.weight(1f),
                ) {
                    ActionIcon(Icons.Outlined.Stop, useContentColor = true)
                    Text(stringResource(R.string.network_stop_vpn))
                }
            }
        }
    }
}

@Composable
private fun ActionIcon(icon: ImageVector, useContentColor: Boolean = false) {
    Icon(
        imageVector = icon,
        contentDescription = null,
        modifier = Modifier.size(Spacing.IconSmall),
        tint = if (useContentColor) {
            androidx.compose.material3.LocalContentColor.current
        } else {
            MaterialTheme.colorScheme.primary
        },
    )
    Spacer(Modifier.width(Spacing.Small))
}
