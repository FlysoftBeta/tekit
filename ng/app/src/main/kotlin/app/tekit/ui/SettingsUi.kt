package app.tekit.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import app.tekit.R

/**
 * The scrolling, width-capped column every page shares.
 *
 * The gutters and the gap between sections live here, so each screen only stacks its content.
 */
@Composable
internal fun SettingsPage(content: @Composable ColumnScope.() -> Unit) {
    Box(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = PageMaxWidth)
                .fillMaxWidth()
                .padding(horizontal = Spacing.Medium)
                .padding(bottom = Spacing.Medium),
            verticalArrangement = Arrangement.spacedBy(Spacing.Medium),
            content = content,
        )
    }
}

/**
 * Collects the rows of one [SettingsSection]; the section sizes and groups them.
 *
 * Material3 1.5 no longer ships `SegmentedListItem`, so the grouped settings look is built from
 * [ListItem] rows inside one [OutlinedCard]. A row is either a plain [row] or one of the settings
 * shapes: [item] for a title/summary/control line and [switchItem] for a switch. A [switchItem]
 * marked [subordinate] is indented under the switch it belongs to.
 */
internal class SettingsSectionScope {
    internal val rows = mutableListOf<@Composable () -> Unit>()

    fun row(content: @Composable () -> Unit) {
        rows += content
    }

    /** A line with a title, an optional summary below it and an optional control at the end. */
    fun item(
        title: String,
        summary: String? = null,
        titleColor: Color = Color.Unspecified,
        onClick: (() -> Unit)? = null,
        leading: (@Composable () -> Unit)? = null,
        trailing: (@Composable () -> Unit)? = null,
        supporting: (@Composable () -> Unit)? = null,
    ) = row {
        SettingsItem(
            title = title,
            summary = summary,
            titleColor = titleColor,
            onClick = onClick,
            leading = leading,
            trailing = trailing,
            supporting = supporting,
        )
    }

    /** A switch row; [subordinate] indents it under the switch above it. */
    fun switchItem(
        title: String,
        checked: Boolean,
        onCheckedChange: (Boolean) -> Unit,
        summary: String? = null,
        subordinate: Boolean = false,
    ) = row {
        SettingsItem(
            title = title,
            summary = summary,
            modifier = if (subordinate) Modifier.padding(start = Spacing.Large) else Modifier,
            onClick = { onCheckedChange(!checked) },
            trailing = { Switch(checked = checked, onCheckedChange = onCheckedChange) },
        )
    }
}

/** The body of [SettingsSectionScope.item], for rows that wrap it. */
@Composable
internal fun SettingsItem(
    title: String,
    summary: String? = null,
    titleColor: Color = Color.Unspecified,
    onClick: (() -> Unit)? = null,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    supporting: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val supportingContent: (@Composable () -> Unit)? = supporting ?: summary?.let { text ->
        { Text(text, style = MaterialTheme.typography.bodySmall) }
    }
    val clickModifier = if (onClick == null) Modifier else Modifier.clickable(onClick = onClick)
    ListItem(
        modifier = modifier.then(clickModifier),
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        leadingContent = leading,
        supportingContent = supportingContent,
        trailingContent = trailing,
    ) {
        Text(text = title, color = titleColor)
    }
}

/**
 * A titled group of rows, like a section of the system settings.
 *
 * The rows share one outlined card and dividers keep them readable; a section whose rows are all
 * hidden in the current state is not drawn at all.
 */
@Composable
internal fun SettingsSection(title: String?, content: SettingsSectionScope.() -> Unit) {
    val rows = SettingsSectionScope().apply(content).rows
    if (rows.isEmpty()) return
    Column(Modifier.fillMaxWidth()) {
        if (title != null) {
            Text(
                text = title,
                modifier = Modifier.padding(start = Spacing.Medium, bottom = Spacing.Small),
                color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.labelLarge,
            )
        }
        OutlinedCard(Modifier.fillMaxWidth()) {
            Column {
                rows.forEachIndexed { index, row ->
                    row()
                    if (index < rows.lastIndex) {
                        HorizontalDivider(Modifier.padding(start = Spacing.Medium))
                    }
                }
            }
        }
    }
}

/** A yes/no value in the trailing slot of a setting row. */
@Composable
internal fun StatusValue(
    granted: Boolean?,
    grantedText: String? = null,
    missingText: String? = null,
    unknownText: String? = null,
) {
    val color = when (granted) {
        true -> MaterialTheme.colorScheme.primary
        false -> MaterialTheme.colorScheme.error
        null -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Text(
        text = when (granted) {
            true -> grantedText ?: stringResource(R.string.status_permissions_granted)
            false -> missingText ?: stringResource(R.string.status_permissions_missing)
            null -> unknownText ?: stringResource(R.string.status_permissions_unknown)
        },
        color = color,
        style = MaterialTheme.typography.labelLarge,
    )
}

/** A destructive or confirmation dialog with a resource-backed cancel action. */
@Composable
internal fun ConfirmDialog(
    title: String,
    text: String,
    confirmLabel: String,
    destructive: Boolean = false,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(text) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(
                    text = confirmLabel,
                    color = if (destructive) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.primary
                    },
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}
