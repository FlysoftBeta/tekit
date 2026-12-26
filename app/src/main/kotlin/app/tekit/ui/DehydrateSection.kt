package app.tekit.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import app.tekit.ProductRuntime
import app.tekit.R
import app.tekit.protocol.UpdatePhase

@Composable
internal fun DehydrateSection(
    snapshot: ProductRuntime.Snapshot,
    busy: Boolean,
    activationRunning: Boolean,
    onDehydrate: () -> Unit,
) {
    val enabled = snapshot.daemonConnected &&
        snapshot.daemonStatus != null &&
        !busy &&
        !activationRunning &&
        snapshot.state.display.trial == null &&
        snapshot.state.installClaims.isEmpty() &&
        snapshot.state.update.phase != UpdatePhase.INSTALLING &&
        snapshot.state.update.phase != UpdatePhase.INSTALLED
    var confirm by remember(enabled) { mutableStateOf(false) }
    SettingsSection(stringResource(R.string.daemon_dehydrate_section)) {
        LinkItem(
            title = stringResource(R.string.daemon_dehydrate),
            summary = stringResource(R.string.daemon_dehydrate_summary),
            icon = TekitIcons.Stop,
            destructive = true,
            enabled = enabled,
            onClick = { confirm = true },
        )
    }
    if (confirm) {
        ConfirmDialog(
            title = stringResource(R.string.daemon_dehydrate),
            text = stringResource(R.string.daemon_dehydrate_confirm),
            confirmLabel = stringResource(R.string.daemon_dehydrate_action),
            destructive = true,
            onConfirm = {
                confirm = false
                onDehydrate()
            },
            onDismiss = { confirm = false },
        )
    }
}
