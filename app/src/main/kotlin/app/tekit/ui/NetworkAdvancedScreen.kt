package app.tekit.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import app.tekit.R

@Composable
internal fun NetworkAdvancedScreen(vpnEnabled: Boolean, onVpnEnabledChange: (Boolean) -> Unit) {
    PageContent {
        SettingsSection(title = null) {
            SwitchItem(
                title = stringResource(R.string.network_vpn_switch),
                summary = stringResource(R.string.network_vpn_summary),
                icon = TekitIcons.Vpn,
                checked = vpnEnabled,
                onCheckedChange = onVpnEnabledChange,
            )
            SectionRow { Hint(stringResource(R.string.network_vpn_boot_reminder)) }
        }
    }
}
