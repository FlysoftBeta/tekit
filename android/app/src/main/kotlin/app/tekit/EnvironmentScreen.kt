package app.tekit

import android.content.ClipData
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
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
import app.tekit.protocol.Endpoints
import app.tekit.protocol.NodeIds
import app.tekit.ui.DetailTopBar
import app.tekit.ui.SectionCard
import kotlinx.coroutines.launch

@Composable
internal fun EnvironmentScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val activation by EngineerModeActivation.state.collectAsStateWithLifecycle()
    val engState by EngConnection.state.collectAsStateWithLifecycle()
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) EngineerModeActivation.refreshEnabled(context)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    BackHandler(onBack = onBack)
    Scaffold(topBar = { DetailTopBar(R.string.environment_title, onBack) }) { padding ->
        LazyColumn(
            modifier = Modifier
                .padding(padding)
                .consumeWindowInsets(padding)
                .fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                EngineerModeCard(
                    daemon = engState.daemonStatus(),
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
        }
    }
}

@Composable
private fun EngineerModeCard(
    daemon: DaemonStatus,
    engUid: Int?,
    activation: ActivationState,
    onAccessibility: () -> Unit,
    onActivate: () -> Unit,
) {
    SectionCard(stringResource(R.string.environment_daemon_title)) {
        Text(
            text = when {
                daemon is DaemonStatus.Disconnected -> stringResource(R.string.daemon_status_disconnected)
                daemon is DaemonStatus.Abnormal -> stringResource(R.string.daemon_status_abnormal)
                engUid != null -> stringResource(R.string.environment_daemon_uid, engUid)
                else -> stringResource(R.string.daemon_status_connected)
            },
            color = when (daemon) {
                DaemonStatus.Disconnected -> MaterialTheme.colorScheme.onSurfaceVariant
                DaemonStatus.Connected -> MaterialTheme.colorScheme.primary
                is DaemonStatus.Abnormal -> MaterialTheme.colorScheme.error
            },
            style = MaterialTheme.typography.bodyLarge,
        )
        if (daemon is DaemonStatus.Abnormal && daemon.detail != null) {
            Text(
                text = daemon.detail,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Text(
            text = stringResource(R.string.environment_daemon_hint),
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

private val runningSteps = setOf(
    ActivationStep.OPENING_ENGINEER_MODE,
    ActivationStep.DEBUG_LOG,
    ActivationStep.ADB_SHELL,
    ActivationStep.SCRIPT_PATH,
    ActivationStep.START,
    ActivationStep.WAITING_ENG,
)
