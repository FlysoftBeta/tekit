package app.tekit.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import app.tekit.R
import app.tekit.catalog.SystemAppBlocklist

@Composable
internal fun SystemAppBlocklistDialog(
    packages: List<String>,
    enabled: Boolean,
    error: String?,
    onBlock: (String) -> Unit,
    onUnblock: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var input by rememberSaveable { mutableStateOf("") }
    var confirmBlock by rememberSaveable { mutableStateOf<String?>(null) }
    val packageName = input.trim()
    val valid = SystemAppBlocklist.isPackageName(packageName)
    val pending = confirmBlock
    if (pending != null) {
        ConfirmSystemAppBlock(
            packageName = pending,
            onConfirm = {
                confirmBlock = null
                if (enabled) {
                    input = ""
                    onBlock(pending)
                }
            },
            onDismiss = { confirmBlock = null },
        )
        return
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.apps_system_blocklist_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.Small)) {
                Text(stringResource(R.string.apps_system_blocklist_hint))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = input,
                        onValueChange = { input = it },
                        modifier = Modifier.weight(1f),
                        label = { Text(stringResource(R.string.apps_system_blocklist_package)) },
                        enabled = enabled,
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                    )
                    TextButton(
                        onClick = { confirmBlock = packageName },
                        enabled = enabled && valid && packageName !in packages,
                    ) {
                        Text(stringResource(R.string.apps_system_blocklist_add))
                    }
                }
                LazyColumn(Modifier.heightIn(max = 300.dp)) {
                    error?.let {
                        item { Text(text = it, color = MaterialTheme.colorScheme.error) }
                    }
                    if (packages.isEmpty()) {
                        item { Text(stringResource(R.string.apps_system_blocklist_empty)) }
                    }
                    items(packages, key = { it }) { blockedPackage ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = blockedPackage,
                                modifier = Modifier.weight(1f),
                                fontFamily = FontFamily.Monospace,
                            )
                            TextButton(onClick = { onUnblock(blockedPackage) }, enabled = enabled) {
                                Text(stringResource(R.string.apps_system_blocklist_remove))
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.apps_system_blocklist_done))
            }
        },
    )
}

@Composable
internal fun ConfirmSystemAppBlock(packageName: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    ConfirmDialog(
        title = stringResource(R.string.apps_system_block_title, packageName),
        text = stringResource(R.string.apps_system_block_text),
        confirmLabel = stringResource(R.string.apps_system_block),
        destructive = true,
        onConfirm = onConfirm,
        onDismiss = onDismiss,
    )
}
