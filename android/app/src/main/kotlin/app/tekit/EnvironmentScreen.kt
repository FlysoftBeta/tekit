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
import app.tekit.activation.ActivationStep
import app.tekit.protocol.Endpoints
import app.tekit.ui.DetailTopBar
import app.tekit.ui.SectionCard
import kotlinx.coroutines.launch

@Composable
internal fun EnvironmentScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val activation by EngineerModeActivation.state.collectAsStateWithLifecycle()
    val connection by SystemdConnection.state.collectAsStateWithLifecycle()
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
                DaemonCard(
                    state = connection,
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
private fun DaemonCard(
    state: SystemdState,
    activation: ActivationState,
    onAccessibility: () -> Unit,
    onActivate: () -> Unit,
) {
    val status = state.status
    val connected = state.connection is Connection.Connected
    SectionCard(stringResource(R.string.environment_daemon_title)) {
        Text(
            text = when {
                !connected -> stringResource(R.string.daemon_status_disconnected)
                status != null -> stringResource(R.string.environment_daemon_uid, status.uid, status.pid)
                else -> stringResource(R.string.daemon_status_connected)
            },
            color = if (connected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyLarge,
        )
        status?.rootd?.let { rootd ->
            Text(
                text = stringResource(R.string.environment_rootd, rootd.pid, rootd.helpers.size),
                style = MaterialTheme.typography.bodyMedium,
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
            Button(onClick = onActivate, enabled = !running(activation)) {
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

private fun running(activation: ActivationState): Boolean = activation.waitingForDaemon ||
    activation.step in RUNNING_STEPS

private val RUNNING_STEPS = setOf(
    ActivationStep.OPENING_ENGINEER_MODE,
    ActivationStep.DEBUG_LOG,
    ActivationStep.ADB_SHELL,
    ActivationStep.COMMAND,
)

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
                text = Endpoints.ENGINEER_DAEMON_COMMAND,
                style = MaterialTheme.typography.bodyMedium,
                fontFamily = FontFamily.Monospace,
            )
        }
        TextButton(
            onClick = {
                scope.launch {
                    clipboard.setClipEntry(
                        ClipEntry(ClipData.newPlainText(Endpoints.ENGINEER_DAEMON_COMMAND, Endpoints.ENGINEER_DAEMON_COMMAND)),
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
