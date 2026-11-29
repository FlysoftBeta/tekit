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
import androidx.compose.runtime.LaunchedEffect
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
import app.tekit.protocol.RpcError

/**
 * Lets the user pick which planned changes to apply. Changes of packages on the blocklist start
 * unselected and come last; every other change starts selected. "管理黑名单" edits the blocklist,
 * which is saved at once and moves the affected changes between the two parts.
 */
@Composable
internal fun AppListReviewDialog(
    review: AppListReview,
    blocklist: List<String>,
    blocklistError: RpcError?,
    onSaveBlocklist: (Set<String>) -> Unit,
    onConfirm: (selected: Set<AppListChangeKey>) -> Unit,
    onDismiss: () -> Unit,
) {
    val entries = review.plan.entries
    val blocked = blocklist.toSet()
    val allKeys = remember(review) { entries.map { it.key() }.toSet() }
    var selected by remember(review) {
        mutableStateOf(entries.filter { it.packageName !in blocked }.map { it.key() }.toSet())
    }
    var shownBlocklist by remember(review) { mutableStateOf(blocked) }
    LaunchedEffect(blocked) {
        val added = blocked - shownBlocklist
        val removed = shownBlocklist - blocked
        selected = selected.filterNot { it.packageName in added }.toSet() +
            entries.filter { it.packageName in removed }.map { it.key() }
        shownBlocklist = blocked
    }
    var managing by remember { mutableStateOf(false) }
    if (managing) {
        BlocklistDialog(
            packages = (entries.map { it.packageName } + blocklist).distinct().sorted(),
            names = entries.associate { it.packageName to it.name },
            blocklist = blocked,
            onSave = {
                managing = false
                onSaveBlocklist(it)
            },
            onDismiss = { managing = false },
        )
    }
    val (blockedEntries, openEntries) = entries.partition { it.packageName in blocked }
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
                    TextButton(onClick = { selected = allKeys }) {
                        Text(stringResource(R.string.apps_update_list_review_select_all))
                    }
                    TextButton(onClick = { selected = emptySet() }) {
                        Text(stringResource(R.string.apps_update_list_review_select_none))
                    }
                }
                blocklistError?.let {
                    Text(
                        text = it.message,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                LazyColumn(Modifier.heightIn(max = 520.dp)) {
                    for (change in AppListChange.entries) {
                        val group = openEntries.filter { it.change == change }
                        if (group.isEmpty()) continue
                        item(key = "header-$change") { SectionHeader(change.title(group.size)) }
                        items(group, key = { "${it.change}-${it.packageName}" }) { entry ->
                            EntryRow(entry, entry.key() in selected) { selected = selected.toggle(entry.key()) }
                        }
                    }
                    if (blockedEntries.isNotEmpty()) {
                        item(key = "header-blocked") {
                            SectionHeader(stringResource(R.string.apps_update_list_review_blocked))
                        }
                        items(blockedEntries, key = { "blocked-${it.change}-${it.packageName}" }) { entry ->
                            EntryRow(entry, entry.key() in selected) { selected = selected.toggle(entry.key()) }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(selected) }) {
                Text(stringResource(R.string.apps_update_list_review_apply))
            }
        },
        dismissButton = {
            Row {
                TextButton(onClick = { managing = true }) {
                    Text(stringResource(R.string.apps_update_list_review_manage))
                }
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.apps_update_list_review_cancel))
                }
            }
        },
    )
}

/** Picks the blocklisted packages among [packages]; nothing is saved until "保存". */
@Composable
private fun BlocklistDialog(
    packages: List<String>,
    names: Map<String, String>,
    blocklist: Set<String>,
    onSave: (Set<String>) -> Unit,
    onDismiss: () -> Unit,
) {
    var checked by remember { mutableStateOf(blocklist) }
    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier.fillMaxWidth(0.6f),
        title = { Text(stringResource(R.string.apps_update_list_blocklist_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.apps_update_list_blocklist_hint),
                    style = MaterialTheme.typography.bodyMedium,
                )
                LazyColumn(Modifier.heightIn(max = 480.dp)) {
                    items(packages, key = { it }) { packageName ->
                        CheckRow(
                            checked = packageName in checked,
                            onToggle = { checked = checked.toggle(packageName) },
                        ) {
                            PackageText(names[packageName], packageName)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(checked) }) {
                Text(stringResource(R.string.apps_update_list_blocklist_save))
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
        text = "$version · ${databasesLabel(entry.databases)}",
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall,
    )
    for (change in entry.fields) {
        Text(
            text = "${change.field.name}: ${change.current.ifEmpty { "∅" }} → ${change.incoming.ifEmpty { "∅" }}",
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
