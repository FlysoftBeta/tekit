package app.tekit

import android.content.ClipData
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.tekit.protocol.Endpoints
import app.tekit.protocol.NodeIds
import app.tekit.ui.DetailTopBar
import app.tekit.ui.SectionCard
import app.tekit.ui.labelRes
import app.tekit.vpn.VpnController
import app.tekit.vpn.VpnState
import kotlinx.coroutines.launch

private val runningSteps = setOf(
    ActivationStep.OPENING_ENGINEER_MODE,
    ActivationStep.DEBUG_LOG,
    ActivationStep.ADB_SHELL,
    ActivationStep.SCRIPT_PATH,
    ActivationStep.START,
    ActivationStep.WAITING_ENG,
)

@Composable
internal fun EnvironmentScreen(onBack: () -> Unit, onMihomo: () -> Unit) {
    val context = LocalContext.current
    val environment: EnvironmentViewModel = viewModel()
    val environmentState by environment.state.collectAsStateWithLifecycle()
    val activation by EngineerModeActivation.state.collectAsStateWithLifecycle()
    val engState by EngConnection.state.collectAsStateWithLifecycle()
    val vpnState by VpnController.state.collectAsStateWithLifecycle()
    val config by ProductRuntime.config.collectAsStateWithLifecycle()
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                EngineerModeActivation.refreshEnabled(context)
                environment.refresh()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    BackHandler(onBack = onBack)
    val consentLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        environment.refresh()
    }
    val authorize = {
        val intent = VpnController.consentIntent(context)
        if (intent == null) {
            environment.refresh()
        } else {
            consentLauncher.launch(intent)
        }
    }
    Scaffold(topBar = { DetailTopBar(R.string.environment_title, onBack) }) { padding ->
        LazyColumn(
            modifier = Modifier.padding(padding).consumeWindowInsets(padding).fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                EngineerModeCard(
                    connected = engState.connection is Connection.Connected,
                    engUid = engState.topology?.nodes?.firstOrNull { it.id == NodeIds.ENG }?.uid,
                    activation = activation,
                    onAccessibility = { EngineerModeActivation.openAccessibilitySettings(context) },
                    onActivate = {
                        EngineerModeActivation.refreshEnabled(context)
                        EngineerModeActivation.start(context)
                    },
                )
            }
            item { ManualGuideCard() }
            item {
                VpnCard(
                    state = vpnState,
                    consentRequired = environmentState.vpnConsentRequired,
                    configured = config != null,
                    onAuthorize = authorize,
                    onStart = { VpnController.start(context) },
                    onStop = { VpnController.stop(context) },
                )
            }
            item {
                AlwaysOnCard(
                    state = environmentState,
                    onOpenSettings = {
                        context.startActivity(
                            Intent(Settings.ACTION_VPN_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    },
                )
            }
            item { MihomoCard(onMihomo) }
        }
    }
}

@Composable
private fun EngineerModeCard(
    connected: Boolean,
    engUid: Int?,
    activation: ActivationState,
    onAccessibility: () -> Unit,
    onActivate: () -> Unit,
) {
    val engLabel = when {
        !connected -> stringResource(R.string.status_disconnected)
        engUid != null -> stringResource(R.string.environment_eng_uid, engUid)
        else -> stringResource(R.string.status_connected)
    }
    SectionCard(stringResource(R.string.environment_eng_title)) {
        Text(
            text = engLabel,
            color = if (connected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyLarge,
        )
        Text(
            text = stringResource(R.string.environment_eng_hint),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
        activation.message?.let { message ->
            Text(
                text = message,
                color = if (activation.step == ActivationStep.FAILED) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        if (!activation.accessibilityEnabled) {
            Button(onClick = onAccessibility) {
                Text(stringResource(R.string.activation_enable_accessibility))
            }
        } else {
            Button(onClick = onActivate, enabled = activation.step !in runningSteps) {
                Text(
                    stringResource(
                        if (activation.step == ActivationStep.FAILED) {
                            R.string.activation_retry
                        } else {
                            R.string.activation_start
                        },
                    ),
                )
            }
        }
    }
}

@Composable
private fun ManualGuideCard() {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    SectionCard(stringResource(R.string.environment_manual_title)) {
        Text(
            text = stringResource(R.string.environment_manual_hint),
            style = MaterialTheme.typography.bodyMedium,
        )
        SelectionContainer {
            Text(
                text = Endpoints.ENG_SCRIPT_PATH,
                style = MaterialTheme.typography.bodyMedium,
                fontFamily = FontFamily.Monospace,
            )
        }
        TextButton(
            onClick = {
                scope.launch {
                    clipboard.setClipEntry(
                        ClipEntry(ClipData.newPlainText(Endpoints.ENG_SCRIPT_PATH, Endpoints.ENG_SCRIPT_PATH)),
                    )
                }
            },
        ) {
            Text(stringResource(R.string.copy_command))
        }
        Text(
            text = stringResource(R.string.environment_script_hint),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
private fun VpnCard(
    state: VpnState,
    consentRequired: Boolean,
    configured: Boolean,
    onAuthorize: () -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
) {
    SectionCard(stringResource(R.string.environment_vpn_title)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(state.labelRes()),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodyLarge,
            )
        }
        if (state is VpnState.Failed) {
            Text(state.message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        Text(
            text = stringResource(
                if (consentRequired) R.string.environment_vpn_consent_required else R.string.environment_vpn_consent_granted,
            ),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
        if (!configured) {
            Text(
                text = stringResource(R.string.environment_vpn_unconfigured),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (consentRequired) {
                Button(onClick = onAuthorize) {
                    Text(stringResource(R.string.environment_vpn_authorize))
                }
            }
            when (state) {
                is VpnState.Running -> Button(onClick = onStop) {
                    Text(stringResource(R.string.environment_vpn_stop))
                }
                is VpnState.Starting -> Button(onClick = {}, enabled = false) {
                    Text(stringResource(R.string.vpn_starting))
                }
                else -> Button(onClick = onStart, enabled = !consentRequired && configured) {
                    Text(stringResource(R.string.environment_vpn_start))
                }
            }
        }
    }
}

@Composable
private fun AlwaysOnCard(state: EnvironmentUiState, onOpenSettings: () -> Unit) {
    val context = LocalContext.current
    val current = state.alwaysOnPackage
    val packageLabel = when {
        current == null -> stringResource(R.string.environment_always_on_unset)
        current == context.packageName -> context.getString(R.string.app_name)
        else -> current
    }
    SectionCard(stringResource(R.string.environment_always_on_title)) {
        Text(stringResource(R.string.environment_always_on_current, packageLabel))
        Text(
            stringResource(
                R.string.environment_always_on_lockdown,
                stringResource(if (state.lockdown) R.string.status_on else R.string.status_off),
            ),
        )
        Text(
            text = stringResource(R.string.environment_always_on_hint),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
        Button(onClick = onOpenSettings) {
            Text(stringResource(R.string.environment_open_vpn_settings))
        }
    }
}

@Composable
private fun MihomoCard(onMihomo: () -> Unit) {
    SectionCard(stringResource(R.string.environment_mihomo_title)) {
        Text(
            text = stringResource(R.string.environment_mihomo_hint),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
        Button(onClick = onMihomo) {
            Text(stringResource(R.string.environment_mihomo_edit))
        }
    }
}
