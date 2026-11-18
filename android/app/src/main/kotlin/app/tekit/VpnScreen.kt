package app.tekit

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tekit.protocol.AlwaysOnVpn
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.vpn.AppFilterMode
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnSettings
import app.tekit.vpn.VpnState

@Composable
internal fun VpnScreen(
    viewModel: VpnViewModel,
    vpnState: VpnState,
    engConnected: Boolean,
    onDashboard: () -> Unit,
    onProfile: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val ui by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var pending by rememberSaveable { mutableStateOf<VpnCommand?>(null) }
    val consentLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val command = pending
        pending = null
        if (it.resultCode == Activity.RESULT_OK && command != null) {
            viewModel.changeVpn(command)
        }
    }
    val requestConsent = {
        val command = pending
        if (command != null) {
            val intent = VpnController.consentIntent(context)
            if (intent == null) {
                pending = null
                viewModel.changeVpn(command)
            } else {
                consentLauncher.launch(intent)
            }
        }
    }
    val notificationLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        requestConsent()
    }
    val requestStart: (VpnCommand) -> Unit = { command ->
        pending = command
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            requestConsent()
        }
    }
    LaunchedEffect(engConnected) {
        if (engConnected) viewModel.loadAlwaysOnOnce()
    }

    val running = vpnState is VpnState.Running
    val canChangeVpn = pending == null && ui.vpnAction != ActionState.Running
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            VpnStatusCard(
                state = vpnState,
                action = ui.vpnAction,
                enabled = canChangeVpn && (running || ui.settingsAction != ActionState.Running),
                onToggle = {
                    if (running) viewModel.changeVpn(VpnCommand.STOP) else requestStart(VpnCommand.START)
                },
            )
        }
        item {
            AppFilterCard(
                settings = ui.settings,
                action = ui.settingsAction,
                apps = ui.launcherApps,
                running = running,
                canRestart = canChangeVpn && ui.settingsAction != ActionState.Running,
                onMode = viewModel::setFilterMode,
                onAdd = { viewModel.openPicker(PackageList.APP_FILTER) },
                onRemove = { viewModel.togglePackage(PackageList.APP_FILTER, it) },
                onRestart = { requestStart(VpnCommand.RESTART) },
            )
        }
        item {
            AlwaysOnCard(
                state = ui.alwaysOn,
                apps = ui.launcherApps,
                connected = engConnected,
                onRefresh = viewModel::refreshAlwaysOn,
                onLockdown = viewModel::setLockdown,
                onAdd = { viewModel.openPicker(PackageList.LOCKDOWN) },
                onRemove = { viewModel.togglePackage(PackageList.LOCKDOWN, it) },
                onSet = viewModel::enableAlwaysOn,
                onDisable = viewModel::disableAlwaysOn,
                onManual = { context.startActivity(Intent(Settings.ACTION_VPN_SETTINGS)) },
            )
        }
        item { VpnDashboardCard(running, onDashboard) }
        item { VpnProfileCard(ui.profile?.saved, ui.profileAction, onProfile) }
    }
    ui.picker?.let { picker ->
        val appFilter = picker.target == PackageList.APP_FILTER
        PackagePickerSheet(
            picker = picker,
            apps = ui.launcherApps,
            action = ui.launcherAction,
            selected = if (appFilter) ui.settings?.packages.orEmpty() else ui.alwaysOn.allowlist,
            enabled = if (appFilter) {
                ui.settingsAction != ActionState.Running
            } else {
                engConnected && ui.alwaysOn.action != ActionState.Running
            },
            onSearch = viewModel::searchApps,
            onToggle = { viewModel.togglePackage(picker.target, it) },
            onDismiss = viewModel::closePicker,
        )
    }
}

@Composable
private fun VpnStatusCard(state: VpnState, action: ActionState, enabled: Boolean, onToggle: () -> Unit) {
    VpnCard(R.string.vpn_status) {
        Text(stringResource(state.labelRes()))
        if (state is VpnState.Failed) {
            Text(state.message, color = MaterialTheme.colorScheme.error)
        }
        Button(onClick = onToggle, enabled = enabled && state != VpnState.Starting) {
            Text(stringResource(if (state is VpnState.Running) R.string.action_stop else R.string.action_start))
        }
        ActionResult(action)
    }
}

@Composable
private fun AppFilterCard(
    settings: VpnSettings?,
    action: ActionState,
    apps: List<LauncherApp>,
    running: Boolean,
    canRestart: Boolean,
    onMode: (AppFilterMode) -> Unit,
    onAdd: () -> Unit,
    onRemove: (String) -> Unit,
    onRestart: () -> Unit,
) {
    VpnCard(R.string.vpn_filter) {
        val enabled = settings != null && action != ActionState.Running
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            for ((index, mode) in AppFilterMode.entries.withIndex()) {
                SegmentedButton(
                    shape = SegmentedButtonDefaults.itemShape(index, AppFilterMode.entries.size),
                    onClick = { onMode(mode) },
                    selected = settings?.mode == mode,
                    enabled = enabled,
                    label = { Text(stringResource(mode.labelRes())) },
                )
            }
        }
        if (settings != null && settings.mode != AppFilterMode.ALL) {
            SelectedPackages(settings.packages, apps, enabled, onAdd, onRemove)
        }
        if (running) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.vpn_filter_restart_hint),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall,
                )
                TextButton(onClick = onRestart, enabled = canRestart) {
                    Text(stringResource(R.string.vpn_restart))
                }
            }
        }
        ActionResult(action)
    }
}

@Composable
private fun AlwaysOnCard(
    state: AlwaysOnState,
    apps: List<LauncherApp>,
    connected: Boolean,
    onRefresh: () -> Unit,
    onLockdown: (Boolean) -> Unit,
    onAdd: () -> Unit,
    onRemove: (String) -> Unit,
    onSet: () -> Unit,
    onDisable: () -> Unit,
    onManual: () -> Unit,
) {
    val enabled = connected && state.action != ActionState.Running
    VpnCard(R.string.vpn_always_on) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val current = state.current
            val summary = if (current == null) {
                stringResource(R.string.vpn_always_on_unread)
            } else {
                stringResource(
                    R.string.vpn_always_on_current,
                    current.packageName ?: stringResource(R.string.vpn_always_on_unset),
                    stringResource(if (current.lockdown) R.string.vpn_always_on_on else R.string.vpn_always_on_off),
                )
            }
            Text(summary, Modifier.weight(1f))
            TextButton(onClick = onRefresh, enabled = enabled) {
                Text(stringResource(R.string.vpn_always_on_refresh))
            }
        }
        if (!connected) {
            Text(stringResource(R.string.eng_disconnected), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.vpn_always_on_lockdown), Modifier.weight(1f))
            Switch(
                checked = state.lockdown,
                onCheckedChange = onLockdown,
                enabled = enabled,
            )
        }
        Text(
            stringResource(R.string.vpn_always_on_lockdown_allowlist),
            style = MaterialTheme.typography.titleSmall,
        )
        SelectedPackages(state.allowlist, apps, enabled, onAdd, onRemove)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onSet, enabled = enabled) {
                Text(stringResource(R.string.vpn_always_on_set))
            }
            TextButton(onClick = onDisable, enabled = enabled) {
                Text(stringResource(R.string.action_close))
            }
            TextButton(onClick = onManual) {
                Text(stringResource(R.string.vpn_always_on_manual))
            }
        }
        ActionResult(state.action)
        val error = (state.action as? ActionState.Failed)?.error
        if (error?.code == ErrorCode.PERMISSION_DENIED || error?.code == ErrorCode.UNSUPPORTED_MODE) {
            Text(stringResource(R.string.vpn_always_on_manual_hint), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun VpnDashboardCard(running: Boolean, onOpen: () -> Unit) {
    VpnCard(R.string.vpn_dashboard) {
        Button(onClick = onOpen, enabled = running) {
            Text(stringResource(R.string.vpn_dashboard_open))
        }
    }
}

@Composable
private fun VpnProfileCard(profile: String?, action: ActionState, onOpen: () -> Unit) {
    VpnCard(R.string.vpn_profile) {
        if (profile != null) {
            val (firstLine, lines, bytes) = remember(profile) {
                val lines = profile.lineSequence()
                val count = lines.count() - if (profile.endsWith('\n') || profile.endsWith('\r')) 1 else 0
                Triple(lines.first(), if (profile.isEmpty()) 0 else count, profile.toByteArray(Charsets.UTF_8).size)
            }
            if (firstLine.isNotEmpty()) {
                Text(
                    text = firstLine,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(stringResource(R.string.vpn_profile_summary, lines, bytes))
        } else {
            ActionResult(action)
        }
        Button(onClick = onOpen) {
            Text(stringResource(R.string.vpn_profile_edit))
        }
    }
}

@Composable
private fun VpnCard(@StringRes title: Int, content: @Composable () -> Unit) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(title), style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

@StringRes
internal fun VpnState.labelRes(): Int = when (this) {
    VpnState.Stopped -> R.string.vpn_stopped
    VpnState.Starting -> R.string.vpn_starting
    is VpnState.Running -> R.string.vpn_running
    is VpnState.Failed -> R.string.vpn_failed
}

@StringRes
private fun AppFilterMode.labelRes(): Int = when (this) {
    AppFilterMode.ALL -> R.string.vpn_filter_all
    AppFilterMode.ALLOW -> R.string.vpn_filter_allow
    AppFilterMode.DISALLOW -> R.string.vpn_filter_disallow
}

@Preview(showBackground = true, widthDp = 420, heightDp = 1040)
@Composable
private fun VpnCardsPreview() {
    MaterialTheme {
        Surface {
            LazyColumn(
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item {
                    VpnStatusCard(VpnState.Running("127.0.0.1:9097", "", 12345), ActionState.Idle, true) {}
                }
                item {
                    AppFilterCard(
                        VpnSettings(1, AppFilterMode.ALLOW, listOf("com.example.browser")),
                        ActionState.Idle, emptyList(), true, true, {}, {}, {}, {},
                    )
                }
                item {
                    AlwaysOnCard(
                        AlwaysOnState(AlwaysOnVpn(Endpoints.APP_PACKAGE, false, emptyList())),
                        emptyList(), true, {}, {}, {}, {}, {}, {}, {},
                    )
                }
                item { VpnDashboardCard(true) {} }
                item { VpnProfileCard("proxies: []\nrules:\n  - MATCH,DIRECT\n", ActionState.Idle) {} }
            }
        }
    }
}
