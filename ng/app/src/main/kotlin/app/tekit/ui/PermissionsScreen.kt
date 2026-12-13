package app.tekit.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import app.tekit.ProductRuntime
import app.tekit.R
import app.tekit.protocol.PermissionSnapshot

/** The four system gates the daemon grants, and the repair action for them. */
@Composable
internal fun PermissionsScreen(
    snapshot: ProductRuntime.Snapshot,
    onRepair: () -> Unit,
    onOpenDaemon: () -> Unit,
) {
    val permissions = snapshot.permissions
    PageContent {
        DaemonNotice(snapshot.daemonConnected, onOpenDaemon)
        SettingsSection(stringResource(R.string.permissions_activation)) {
            SettingsItem(
                title = stringResource(R.string.permission_accessibility),
                summary = stringResource(R.string.permission_accessibility_summary),
                icon = TekitIcons.Accessibility,
                trailing = { StatusValue(permissions?.accessibility) },
            )
        }
        SettingsSection(stringResource(R.string.vpn_title)) {
            SettingsItem(
                title = stringResource(R.string.permission_vpn_appop),
                summary = stringResource(R.string.permission_vpn_appop_summary),
                icon = TekitIcons.Vpn,
                trailing = { StatusValue(permissions?.vpnAppOp) },
            )
            SettingsItem(
                title = stringResource(R.string.permission_always_on),
                summary = stringResource(R.string.permission_always_on_summary),
                icon = TekitIcons.Network,
                trailing = { StatusValue(permissions?.alwaysOnVpn) },
            )
            SettingsItem(
                title = stringResource(R.string.permission_lockdown),
                summary = stringResource(R.string.permission_lockdown_summary),
                icon = TekitIcons.Lock,
                trailing = { StatusValue(permissions?.lockdown) },
            )
        }
        FilledTonalButton(
            onClick = onRepair,
            enabled = snapshot.daemonConnected,
            modifier = Modifier.fillMaxWidth(),
        ) {
            ButtonIcon(TekitIcons.Repair)
            Text(stringResource(R.string.permissions_repair))
        }
    }
}

/** The granted share of the gates, e.g. `3/4`. */
@Composable
internal fun PermissionsValue(permissions: PermissionSnapshot?) {
    val granted = permissions?.grantedCount
    val text = stringResource(R.string.permissions_count, granted ?: 0, PERMISSION_COUNT)
    StatusValue(
        ok = granted?.let { it == PERMISSION_COUNT },
        okText = text,
        problemText = text,
    )
}

internal val PermissionSnapshot.grantedCount: Int
    get() = listOf(accessibility, vpnAppOp, alwaysOnVpn, lockdown).count { it }

internal const val PERMISSION_COUNT = 4
