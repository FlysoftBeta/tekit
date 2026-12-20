package app.tekit.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedIconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import app.tekit.R
import app.tekit.state.AppConfig
import app.tekit.state.DockOpenMode

/** What tekit changes on the tablet itself: the display, the OEM restrictions and its admin. */
@Composable
internal fun DeviceScreen(
    config: AppConfig,
    connected: Boolean,
    busy: Boolean,
    dockOpenMode: DockOpenMode,
    companionInstalled: Boolean,
    companionBusy: Boolean,
    onDockOpenModeChange: (DockOpenMode) -> Unit,
    onOpenOverlaySettings: () -> Unit,
    densityPercent: Int?,
    densityUnavailable: Boolean,
    onDensityAdjust: (Int) -> Unit,
    onDensityApply: () -> Unit,
    onUpdateConfig: ((AppConfig) -> AppConfig) -> Unit,
    onLocalAdmin: () -> Unit,
    onOpenStatus: () -> Unit,
) {
    PageContent(
        header = { DaemonNotice(connected, onOpenStatus) },
        secondary = {
            SettingsSection(stringResource(R.string.device_admin_section)) {
                LinkItem(
                    title = stringResource(R.string.device_local_admin),
                    summary = stringResource(R.string.device_local_admin_summary),
                    icon = TekitIcons.Admin,
                    onClick = onLocalAdmin,
                )
            }
            SettingsSection(stringResource(R.string.device_display)) {
                SettingsItem(
                    title = stringResource(R.string.device_density),
                    summary = stringResource(R.string.device_density_summary),
                    icon = TekitIcons.Density,
                )
                SectionRow {
                    DensityControls(
                        busy = busy,
                        connected = connected,
                        percent = densityPercent,
                        unavailable = densityUnavailable,
                        onAdjust = onDensityAdjust,
                        onApply = onDensityApply,
                    )
                }
            }
        },
    ) {
        DockOpenSettings(
            mode = dockOpenMode,
            companionInstalled = companionInstalled,
            daemonReady = connected,
            companionBusy = companionBusy,
            busy = busy,
            onSelect = onDockOpenModeChange,
            onOpenOverlaySettings = onOpenOverlaySettings,
        )
        SettingsSection(stringResource(R.string.device_restrictions)) {
            SwitchItem(
                title = stringResource(R.string.device_usb),
                summary = stringResource(R.string.device_usb_summary),
                icon = TekitIcons.Usb,
                checked = config.usbDebugging,
                onCheckedChange = { checked -> onUpdateConfig { it.copy(usbDebugging = checked) } },
            )
            SwitchItem(
                title = stringResource(R.string.device_documents_ui),
                summary = stringResource(R.string.device_documents_ui_summary),
                icon = TekitIcons.Folder,
                checked = config.allowDocumentsUi,
                onCheckedChange = { checked -> onUpdateConfig { it.copy(allowDocumentsUi = checked) } },
            )
            SwitchItem(
                title = stringResource(R.string.device_bluetooth),
                summary = stringResource(R.string.device_bluetooth_summary),
                icon = TekitIcons.Bluetooth,
                checked = config.allowBluetooth,
                onCheckedChange = { checked -> onUpdateConfig { it.copy(allowBluetooth = checked) } },
            )
        }
    }
}

@Composable
private fun DensityControls(
    busy: Boolean,
    connected: Boolean,
    percent: Int?,
    unavailable: Boolean,
    onAdjust: (Int) -> Unit,
    onApply: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.Small),
    ) {
        OutlinedIconButton(
            onClick = { onAdjust(-DENSITY_STEP) },
            enabled = !busy && percent != null && percent > DensityPercent.MIN,
        ) {
            Icon(
                imageVector = TekitIcons.Remove,
                contentDescription = stringResource(R.string.device_density_decrease),
            )
        }
        Text(
            text = when {
                !connected -> stringResource(R.string.device_density_dash)
                percent != null -> stringResource(R.string.device_density_value, percent)
                unavailable -> stringResource(R.string.device_density_unavailable)
                else -> stringResource(R.string.device_density_loading)
            },
            style = MaterialTheme.typography.headlineSmall,
            textAlign = TextAlign.Center,
            modifier = Modifier.weight(1f),
        )
        OutlinedIconButton(
            onClick = { onAdjust(DENSITY_STEP) },
            enabled = !busy && percent != null && percent < DensityPercent.MAX,
        ) {
            Icon(
                imageVector = TekitIcons.Add,
                contentDescription = stringResource(R.string.device_density_increase),
            )
        }
        FilledTonalButton(
            onClick = onApply,
            enabled = connected && !busy && (percent != null || unavailable),
        ) {
            ButtonIcon(TekitIcons.Check)
            Text(stringResource(R.string.device_density_apply))
        }
    }
}

private const val DENSITY_STEP = 5
