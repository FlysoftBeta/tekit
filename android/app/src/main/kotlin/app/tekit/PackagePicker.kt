package app.tekit

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import app.tekit.protocol.Endpoints

@Composable
internal fun SelectedPackages(
    packages: List<String>,
    apps: List<LauncherApp>,
    enabled: Boolean,
    onAdd: () -> Unit,
    onRemove: (String) -> Unit,
) {
    val labels = remember(apps) { apps.associate { it.packageName to it.label } }
    for (packageName in packages) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            AppName(packageName, labels[packageName], Modifier.weight(1f))
            IconButton(onClick = { onRemove(packageName) }, enabled = enabled) {
                Icon(
                    painterResource(R.drawable.ic_remove),
                    contentDescription = stringResource(R.string.vpn_remove_app, labels[packageName] ?: packageName),
                )
            }
        }
    }
    TextButton(onClick = onAdd, enabled = enabled) {
        Text(stringResource(R.string.vpn_add_apps))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PackagePickerSheet(
    picker: PackagePicker,
    apps: List<LauncherApp>,
    action: ActionState,
    selected: List<String>,
    enabled: Boolean,
    onSearch: (String) -> Unit,
    onToggle: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val results = remember(picker, apps) {
        val query = picker.query.trim()
        apps.filter {
            val selectable = picker.target != PackageList.APP_FILTER || it.packageName != Endpoints.APP_PACKAGE
            selectable && (it.label.contains(query, ignoreCase = true) || it.packageName.contains(query, ignoreCase = true))
        }
    }
    val selectedPackages = remember(selected) { selected.toSet() }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            modifier = Modifier.fillMaxHeight(0.9f).imePadding(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.vpn_add_apps),
                modifier = Modifier.padding(horizontal = 16.dp),
                style = MaterialTheme.typography.titleLarge,
            )
            OutlinedTextField(
                value = picker.query,
                onValueChange = onSearch,
                label = { Text(stringResource(R.string.vpn_search_apps)) },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                singleLine = true,
            )
            if (action == ActionState.Idle && results.isNotEmpty()) {
                LazyColumn(Modifier.weight(1f)) {
                    items(results, key = { it.packageName }) { app ->
                        PickerAppRow(
                            app = app,
                            checked = app.packageName in selectedPackages,
                            enabled = enabled,
                            onToggle = { onToggle(app.packageName) },
                        )
                    }
                }
            } else {
                Column(Modifier.padding(horizontal = 16.dp)) {
                    if (action == ActionState.Idle) {
                        Text(stringResource(R.string.vpn_no_apps))
                    } else {
                        ActionResult(action)
                    }
                }
            }
        }
    }
}

@Composable
private fun PickerAppRow(app: LauncherApp, checked: Boolean, enabled: Boolean, onToggle: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(value = checked, enabled = enabled, role = Role.Checkbox, onValueChange = { onToggle() })
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Image(bitmap = app.icon, contentDescription = null, modifier = Modifier.size(36.dp))
        AppName(app.packageName, app.label, Modifier.weight(1f))
        Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
private fun AppName(packageName: String, label: String?, modifier: Modifier) {
    Column(modifier) {
        Text(label ?: packageName, style = MaterialTheme.typography.bodyMedium)
        if (label != null && label != packageName) {
            Text(
                packageName,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
