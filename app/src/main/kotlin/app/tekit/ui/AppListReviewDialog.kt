package app.tekit.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import app.tekit.R
import app.tekit.protocol.AppListChange
import app.tekit.protocol.AppListChangeKey
import app.tekit.protocol.AppListPlan
import app.tekit.protocol.AppListPlanEntry
import app.tekit.protocol.AppListVersion

/** Lets the user pick which planned catalogue changes to apply. */
@Composable
internal fun AppListReviewDialog(
    plan: AppListPlan,
    onApply: (Set<AppListChangeKey>) -> Unit,
    onDismiss: () -> Unit,
) {
    val entries = plan.entries
    val allKeys = remember(plan) { entries.map { it.key() }.toSet() }
    var selected by remember(plan) { mutableStateOf(allKeys) }
    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier.fillMaxWidth(0.8f),
        title = { Text(stringResource(R.string.apps_update_list_review_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.Small)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = stringResource(R.string.apps_update_list_review_summary, plan.synced),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    TextButton(onClick = { selected = allKeys }) {
                        Text(stringResource(R.string.apps_update_list_review_select_all))
                    }
                    TextButton(onClick = { selected = emptySet() }) {
                        Text(stringResource(R.string.apps_update_list_review_select_none))
                    }
                }
                LazyColumn(Modifier.heightIn(max = 520.dp)) {
                    for (change in AppListChange.entries) {
                        val group = entries.filter { it.change == change }
                        if (group.isEmpty()) continue
                        item(key = "header-$change") { SectionHeader(change.title(group.size)) }
                        items(group, key = { "${it.change}-${it.packageName}" }) { entry ->
                            EntryRow(entry, entry.key() in selected) {
                                selected = selected.toggle(entry.key())
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onApply(selected) }) {
                Text(stringResource(R.string.apps_update_list_review_apply))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.apps_update_list_review_cancel))
            }
        },
    )
}

@Composable
private fun EntryRow(entry: AppListPlanEntry, checked: Boolean, onToggle: () -> Unit) {
    CheckRow(checked = checked, onToggle = onToggle) { EntryText(entry) }
}

@Composable
private fun SectionHeader(text: String) {
    Column {
        HorizontalDivider(Modifier.padding(top = Spacing.Small))
        Text(
            text = text,
            modifier = Modifier.padding(vertical = Spacing.XSmall),
            style = MaterialTheme.typography.titleSmall,
        )
    }
}

@Composable
private fun CheckRow(
    checked: Boolean,
    onToggle: () -> Unit,
    content: @Composable () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggle),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = { onToggle() })
        Column(Modifier.weight(1f)) { content() }
    }
}

@Composable
private fun EntryText(entry: AppListPlanEntry) {
    PackageText(entry.name, entry.packageName)
    val version = when (entry.change) {
        AppListChange.INSERT -> entry.incoming.label()
        AppListChange.UPDATE -> "${entry.current.label()} → ${entry.incoming.label()}"
        AppListChange.DELETE -> entry.current.label()
    }
    Text(
        text = version,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall,
    )
    for (change in entry.fields) {
        Text(
            text = "${change.field.name}: ${change.current.ifEmpty { "∅" }} → " +
                change.incoming.ifEmpty { "∅" },
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            color = MaterialTheme.colorScheme.tertiary,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
        )
    }
}

@Composable
private fun PackageText(name: String?, packageName: String) {
    if (name != null && name != packageName) {
        Text(
            text = name,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
    Text(
        text = packageName,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall,
        fontFamily = FontFamily.Monospace,
    )
}

@Composable
private fun AppListChange.title(count: Int): String = when (this) {
    AppListChange.INSERT -> stringResource(R.string.apps_update_list_review_insert, count)
    AppListChange.UPDATE -> stringResource(R.string.apps_update_list_review_update, count)
    AppListChange.DELETE -> stringResource(R.string.apps_update_list_review_delete, count)
}

private fun AppListVersion?.label(): String = when {
    this == null -> "?"
    name.isBlank() -> code.toString()
    else -> "$name ($code)"
}

private fun AppListPlanEntry.key() = AppListChangeKey(packageName, change)

private fun <T> Set<T>.toggle(value: T): Set<T> = if (value in this) this - value else this + value
