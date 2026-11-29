package app.tekit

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
import app.tekit.protocol.AppListChange
import app.tekit.protocol.AppListChangeKey
import app.tekit.protocol.AppListDatabase
import app.tekit.protocol.AppListPlanEntry
import app.tekit.protocol.AppListVersion

/**
 * Lets the user pick which planned changes to apply and which packages to put on, or take off,
 * the app-list blocklist. Every change starts selected; plan packages start off the blocklist and
 * come last, followed by the packages already on it.
 */
@Composable
internal fun AppListReviewDialog(
    review: AppListReview,
    savedBlocklist: List<String>,
    onConfirm: (selected: Set<AppListChangeKey>, blocklist: Set<String>) -> Unit,
    onDismiss: () -> Unit,
) {
    val entries = review.plan.entries
    val allKeys = remember(review) { entries.map { it.key() }.toSet() }
    var selected by remember(review) { mutableStateOf(allKeys) }
    var blocklist by remember(review) { mutableStateOf(savedBlocklist.toSet()) }
    val planPackages = remember(review) {
        entries.distinctBy { it.packageName }.sortedBy { it.packageName }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier.fillMaxWidth(0.8f),
        title = { Text(stringResource(R.string.apps_update_list_review_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = stringResource(R.string.apps_update_list_review_summary, review.plan.synced),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    if (entries.isNotEmpty()) {
                        TextButton(onClick = { selected = allKeys }) {
                            Text(stringResource(R.string.apps_update_list_review_select_all))
                        }
                        TextButton(onClick = { selected = emptySet() }) {
                            Text(stringResource(R.string.apps_update_list_review_select_none))
                        }
                    }
                }
                LazyColumn(Modifier.heightIn(max = 520.dp)) {
                    if (entries.isEmpty()) {
                        item {
                            Text(
                                text = stringResource(R.string.apps_update_list_review_empty),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                    for (change in AppListChange.entries) {
                        val group = entries.filter { it.change == change }
                        if (group.isEmpty()) continue
                        item(key = "header-$change") { SectionHeader(change.title(group.size)) }
                        items(group, key = { "${it.change}-${it.packageName}" }) { entry ->
                            val blocked = entry.packageName in blocklist
                            CheckRow(
                                checked = entry.key() in selected && !blocked,
                                enabled = !blocked,
                                onToggle = { selected = selected.toggle(entry.key()) },
                            ) {
                                EntryText(entry)
                            }
                        }
                    }
                    if (planPackages.isNotEmpty()) {
                        item(key = "header-blocklist") {
                            SectionHeader(stringResource(R.string.apps_update_list_review_blocklist))
                        }
                        items(planPackages, key = { "block-${it.packageName}" }) { entry ->
                            CheckRow(
                                checked = entry.packageName in blocklist,
                                enabled = true,
                                onToggle = { blocklist = blocklist.toggle(entry.packageName) },
                            ) {
                                PackageText(entry.name, entry.packageName)
                            }
                        }
                    }
                    if (savedBlocklist.isNotEmpty()) {
                        item(key = "header-blocked") {
                            SectionHeader(stringResource(R.string.apps_update_list_review_blocked))
                        }
                        items(savedBlocklist, key = { "blocked-$it" }) { packageName ->
                            CheckRow(
                                checked = packageName in blocklist,
                                enabled = true,
                                onToggle = { blocklist = blocklist.toggle(packageName) },
                            ) {
                                PackageText(null, packageName)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(selected, blocklist) }) {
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
private fun SectionHeader(text: String) {
    Column {
        HorizontalDivider(Modifier.padding(top = 8.dp))
        Text(
            text = text,
            modifier = Modifier.padding(vertical = 6.dp),
            style = MaterialTheme.typography.titleSmall,
        )
    }
}

@Composable
private fun CheckRow(
    checked: Boolean,
    enabled: Boolean,
    onToggle: () -> Unit,
    content: @Composable () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onToggle),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = { onToggle() }, enabled = enabled)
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
        text = "$version · ${databasesLabel(entry.databases)}",
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall,
    )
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

@Composable
private fun databasesLabel(databases: List<AppListDatabase>): String = when (databases.toSet()) {
    setOf(AppListDatabase.STORE) -> stringResource(R.string.apps_update_list_review_databases_store)
    setOf(AppListDatabase.SERVICE) -> stringResource(R.string.apps_update_list_review_databases_service)
    else -> stringResource(R.string.apps_update_list_review_databases_both)
}

private fun AppListVersion?.label(): String = when {
    this == null -> "?"
    name.isBlank() -> code.toString()
    else -> "$name ($code)"
}

private fun AppListPlanEntry.key() = AppListChangeKey(packageName, change)

private fun <T> Set<T>.toggle(value: T): Set<T> = if (value in this) this - value else this + value
