package app.tekit.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItemColors
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.ListItemShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.tekit.R

/** The scrolling, width-capped column the settings-style pages share. */
@Composable
internal fun SettingsPage(content: @Composable ColumnScope.() -> Unit) {
    Box(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier.widthIn(max = SETTINGS_WIDTH).fillMaxWidth().padding(bottom = 16.dp),
            content = content,
        )
    }
}

private val SETTINGS_WIDTH = 720.dp

/** Collects the rows of a [SettingsSection]; each row is drawn with its place in the group. */
internal class SettingsSectionScope {
    internal val rows = mutableListOf<@Composable (ListItemShapes) -> Unit>()

    fun row(content: @Composable (ListItemShapes) -> Unit) {
        rows += content
    }

    /** A line with a title, an optional summary below it and an optional control at the end. */
    fun item(
        title: String,
        summary: String? = null,
        titleColor: Color = Color.Unspecified,
        onClick: (() -> Unit)? = null,
        trailing: (@Composable () -> Unit)? = null,
        supporting: (@Composable () -> Unit)? = null,
    ) = row { shapes -> SettingsItem(shapes, title, summary, titleColor, onClick, trailing, supporting) }

    /**
     * A switch row; a [subordinate] row is indented under the switch above it. With [expanded] the
     * row also carries a button that shows or hides its subordinate rows through [onExpandedChange].
     */
    fun switchItem(
        title: String,
        checked: Boolean,
        onCheckedChange: (Boolean) -> Unit,
        summary: String? = null,
        subordinate: Boolean = false,
        expanded: Boolean? = null,
        onExpandedChange: (Boolean) -> Unit = {},
    ) = row { shapes ->
        SegmentedListItem(
            modifier = if (subordinate) Modifier.padding(start = 24.dp) else Modifier,
            checked = checked,
            onCheckedChange = onCheckedChange,
            shapes = shapes,
            colors = rowColors(),
            trailingContent = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (expanded != null) ExpandButton(expanded, onExpandedChange)
                    Switch(checked = checked, onCheckedChange = null)
                }
            },
            supportingContent = summary?.let { { Text(it) } },
        ) {
            Text(title)
        }
    }
}

@Composable
private fun ExpandButton(expanded: Boolean, onExpandedChange: (Boolean) -> Unit) {
    val rotation by animateFloatAsState(if (expanded) 180f else 0f, label = "expand")
    IconButton(onClick = { onExpandedChange(!expanded) }) {
        Icon(
            painter = painterResource(R.drawable.ic_expand_more),
            contentDescription = stringResource(if (expanded) R.string.settings_collapse else R.string.settings_expand),
            modifier = Modifier.rotate(rotation),
        )
    }
}

/** The body of [SettingsSectionScope.item], for rows that wrap it. */
@Composable
internal fun SettingsItem(
    shapes: ListItemShapes,
    title: String,
    summary: String? = null,
    titleColor: Color = Color.Unspecified,
    onClick: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    supporting: (@Composable () -> Unit)? = null,
) {
    val supportingContent: (@Composable () -> Unit)? = supporting ?: summary?.let { { Text(it) } }
    if (onClick != null) {
        SegmentedListItem(
            onClick = onClick,
            shapes = shapes,
            colors = rowColors(),
            trailingContent = trailing,
            supportingContent = supportingContent,
        ) {
            Text(title, color = titleColor)
        }
    } else {
        SegmentedListItem(
            shapes = shapes,
            colors = rowColors(),
            trailingContent = trailing,
            supportingContent = supportingContent,
        ) {
            Text(title, color = titleColor)
        }
    }
}

/** Segmented rows default to the page's own surface; a container tone keeps each group visible. */
@Composable
internal fun rowColors(): ListItemColors =
    ListItemDefaults.segmentedColors(
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        selectedContainerColor = MaterialTheme.colorScheme.surfaceContainer,
    )

/**
 * A titled group of segmented rows, like a section of the system settings. A section whose rows
 * are all hidden in the current state is not drawn at all.
 */
@Composable
internal fun SettingsSection(title: String?, content: SettingsSectionScope.() -> Unit) {
    val rows = SettingsSectionScope().apply(content).rows
    if (rows.isEmpty()) return
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        if (title != null) {
            Text(
                text = title,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 8.dp),
                color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.labelLarge,
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
            rows.forEachIndexed { index, row ->
                // One fixed shape per row: the state morphs (checked, pressed) round the wrong
                // corners, and the clip keeps the ripple inside the row.
                val shape = ListItemDefaults.segmentedShapes(index, rows.size).shape
                Box(Modifier.clip(shape)) { row(ListItemShapes(shape, shape, shape, shape, shape, shape)) }
            }
        }
    }
}

/** A message strip at the top of a list that stays until the user closes it. */
@Composable
internal fun MessageBanner(
    onDismiss: () -> Unit,
    error: Boolean,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        shape = MaterialTheme.shapes.large,
        color = if (error) colors.errorContainer else colors.secondaryContainer,
        contentColor = if (error) colors.onErrorContainer else colors.onSecondaryContainer,
    ) {
        Row(
            modifier = Modifier.padding(start = 16.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f).padding(vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                content = content,
            )
            IconButton(onClick = onDismiss) {
                Icon(painterResource(R.drawable.ic_close), contentDescription = stringResource(R.string.dismiss))
            }
        }
    }
}
