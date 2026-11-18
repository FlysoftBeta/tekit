package app.tekit

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tekit.protocol.Endpoints

@Composable
internal fun CapabilitiesScreen(
    viewModel: CapabilitiesViewModel,
    connected: Boolean,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    LazyColumn(
        modifier = modifier.fillMaxSize().imePadding(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            OutlinedTextField(
                value = state.packageName,
                onValueChange = viewModel::setPackageName,
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.field_package_name)) },
                singleLine = true,
            )
        }
        item {
            CapabilityCard(
                R.string.capability_ping, state[Capability.PING], connected,
                CardAction(R.string.action_ping_all, viewModel::pingAll),
            )
        }
        item {
            CapabilityCard(
                R.string.capability_resolve_uid, state[Capability.RESOLVE_UID], connected,
                CardAction(R.string.action_query, viewModel::resolveUid),
            )
        }
        item {
            CapabilityCard(
                R.string.role_cmdsrv, state[Capability.CMDSRV], connected,
                CardAction(R.string.action_start, viewModel::startCmdSrv),
                CardAction(R.string.action_stop, viewModel::stopCmdSrv),
            )
        }
        item {
            CapabilityCard(
                R.string.role_cmdsrvpriv, state[Capability.CMDSRV_PRIV], connected,
                CardAction(R.string.action_open, viewModel::openPriv),
                CardAction(R.string.action_whoami, viewModel::privWhoami),
                CardAction(R.string.action_close, viewModel::closePriv),
            )
        }
        item { FileCapabilityCard(state, connected, viewModel) }
        item {
            CapabilityCard(
                R.string.role_adb, state[Capability.ADB], connected,
                CardAction(R.string.action_stop_adb, viewModel::stopAdb),
            )
        }
    }
}

@Composable
private fun FileCapabilityCard(
    state: CapabilitiesState,
    connected: Boolean,
    viewModel: CapabilitiesViewModel,
) {
    CapabilityCard(
        R.string.capability_file, state[Capability.FILE], connected,
        CardAction(R.string.action_write, viewModel::writeFile),
        CardAction(R.string.action_read, viewModel::readFile),
        form = {
            OutlinedTextField(
                value = state.path,
                onValueChange = viewModel::setPath,
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.field_path)) },
                singleLine = true,
            )
            OutlinedTextField(
                value = state.writeContent,
                onValueChange = viewModel::setWriteContent,
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.field_write_content)) },
                minLines = 3,
                maxLines = 8,
            )
        },
        resultContent = {
            state.readContent?.let {
                OutlinedTextField(
                    value = it,
                    onValueChange = {},
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.field_read_content)) },
                    readOnly = true,
                    minLines = 3,
                    maxLines = 8,
                )
            }
        },
    )
}

private data class CardAction(@StringRes val label: Int, val onClick: () -> Unit)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CapabilityCard(
    @StringRes title: Int,
    state: ActionState,
    connected: Boolean,
    vararg actions: CardAction,
    form: @Composable () -> Unit = {},
    resultContent: @Composable () -> Unit = {},
) {
    val enabled = connected && state != ActionState.Running
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(title), style = MaterialTheme.typography.titleMedium)
            form()
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (action in actions) {
                    Button(onClick = action.onClick, enabled = enabled) {
                        Text(stringResource(action.label))
                    }
                }
            }
            ActionResult(state)
            resultContent()
        }
    }
}

@Composable
internal fun ActionResult(state: ActionState) {
    val typography = MaterialTheme.typography
    val colors = MaterialTheme.colorScheme
    when (state) {
        ActionState.Idle -> Unit
        ActionState.Running -> Text(
            stringResource(R.string.action_running),
            color = colors.onSurfaceVariant,
            style = typography.bodyMedium,
        )
        is ActionState.Succeeded -> Text(state.text, style = typography.bodyMedium)
        is ActionState.Failed -> Text(
            text = stringResource(
                R.string.action_error,
                state.error.code.name,
                stringResource(state.error.code.executionLabelRes()),
                state.error.message,
            ),
            color = colors.error,
            style = typography.bodyMedium,
        )
    }
}

@Preview(showBackground = true, widthDp = 400)
@Composable
private fun CapabilityCardPreview() {
    MaterialTheme {
        Surface {
            Column(Modifier.padding(16.dp)) {
                CapabilityCard(
                    R.string.capability_resolve_uid,
                    ActionState.Succeeded(
                        stringResource(R.string.result_uid, Endpoints.APP_PACKAGE, 10100),
                    ),
                    true,
                    CardAction(R.string.action_query) {},
                )
            }
        }
    }
}
