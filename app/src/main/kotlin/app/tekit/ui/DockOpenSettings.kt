package app.tekit.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import app.tekit.R
import app.tekit.dock.canDrawDockOverlay
import app.tekit.state.DockOpenMode

@Composable
internal fun DockOpenSettings(
    mode: DockOpenMode,
    companionInstalled: Boolean,
    daemonReady: Boolean,
    companionBusy: Boolean,
    busy: Boolean,
    onSelect: (DockOpenMode) -> Unit,
    onOpenOverlaySettings: () -> Unit,
) {
    val context = LocalContext.current
    var overlayAllowed by remember(context, mode) {
        mutableStateOf(mode == DockOpenMode.OVERLAY && canDrawDockOverlay(context))
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        overlayAllowed = mode == DockOpenMode.OVERLAY && canDrawDockOverlay(context)
    }
    val title = stringResource(R.string.dock_open_title)
    var choosing by rememberSaveable { mutableStateOf(false) }
    SettingsSection(title = null) {
        LinkItem(
            title = title,
            icon = TekitIcons.Panel,
            value = { ValueText(stringResource(mode.label)) },
            enabled = !busy,
            onClick = { choosing = true },
        )
        if (mode == DockOpenMode.OVERLAY && !overlayAllowed) {
            LinkItem(
                title = stringResource(R.string.dock_open_overlay_settings),
                summary = stringResource(R.string.dock_open_overlay_permission),
                icon = TekitIcons.OpenExternal,
                onClick = onOpenOverlaySettings,
            )
        }
    }
    if (choosing) {
        val homeUnavailable = when {
            !companionInstalled -> stringResource(R.string.dock_open_home_needs_companion)
            !daemonReady -> stringResource(R.string.dock_open_home_needs_daemon)
            companionBusy -> stringResource(R.string.dock_open_home_companion_busy)
            else -> null
        }
        AlertDialog(
            title = { Text(title) },
            onDismissRequest = { choosing = false },
            text = {
                Column(Modifier.selectableGroup()) {
                    dockOpenChoices.forEach { choice ->
                        val unavailable = if (choice == DockOpenMode.HOME) homeUnavailable else null
                        val enabled = !busy && unavailable == null
                        SettingsItem(
                            title = stringResource(choice.label),
                            summary = unavailable,
                            enabled = enabled,
                            modifier = Modifier.selectable(
                                selected = choice == mode,
                                enabled = enabled,
                                role = Role.RadioButton,
                                onClick = {
                                    choosing = false
                                    if (choice != mode) onSelect(choice)
                                },
                            ),
                            leading = {
                                RadioButton(selected = choice == mode, onClick = null, enabled = enabled)
                            },
                        )
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { choosing = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

private val dockOpenChoices = listOf(DockOpenMode.HOME, DockOpenMode.OVERLAY, DockOpenMode.OFF)

@get:StringRes
private val DockOpenMode.label: Int
    get() = when (this) {
        DockOpenMode.HOME -> R.string.dock_open_home
        DockOpenMode.OVERLAY -> R.string.dock_open_overlay
        DockOpenMode.OFF -> R.string.dock_open_off
    }
