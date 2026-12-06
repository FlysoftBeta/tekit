package app.tekit

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tekit.ui.ActionFeedback
import app.tekit.ui.Hint

/** The MITM mock switches, opened from the network tab; each switch takes effect at once. */
@Composable
internal fun MocksDialog(config: ConfigViewModel, onDismiss: () -> Unit) {
    val state by config.state.collectAsStateWithLifecycle()
    ConfigDialog(title = stringResource(R.string.mocks_title), onDismiss = onDismiss) {
        Hint(stringResource(R.string.mocks_hint))
        for (option in MockOption.entries) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(option.label),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Switch(
                    checked = option.enabled(state.mocks),
                    onCheckedChange = { config.setMock(option, it) },
                )
            }
        }
        ActionFeedback(state.action)
    }
}

@Composable
private fun ConfigDialog(title: String, onDismiss: () -> Unit, content: @Composable () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                content()
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.dialog_done)) }
        },
    )
}
