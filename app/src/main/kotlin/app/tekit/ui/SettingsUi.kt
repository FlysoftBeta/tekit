package app.tekit.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.tekit.R

/**
 * The scrolling body every page shares.
 *
 * On a tablet-wide window [secondary] sits beside the main column; otherwise it follows below. A
 * page without it stays one readable, width-capped column. [header] spans both columns.
 */
@Composable
internal fun PageContent(
    secondary: (@Composable ColumnScope.() -> Unit)? = null,
    header: @Composable ColumnScope.() -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val twoColumns = secondary != null && maxWidth >= TwoColumnMinWidth
        Box(
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
            contentAlignment = Alignment.TopCenter,
        ) {
            PageColumn(
                Modifier
                    .widthIn(max = if (twoColumns) TwoColumnMaxWidth else PageMaxWidth)
                    .fillMaxWidth()
                    .padding(start = Spacing.Medium, end = Spacing.Medium, bottom = Spacing.Large),
            ) {
                header()
                if (secondary != null && twoColumns) {
                    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.Large)) {
                        PageColumn(Modifier.weight(1f), content)
                        PageColumn(Modifier.weight(1f), secondary)
                    }
                } else {
                    content()
                    secondary?.invoke(this)
                }
            }
        }
    }
}

@Composable
private fun PageColumn(modifier: Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(Spacing.Large),
        content = content,
    )
}

/** A group of rows sharing one rounded shape, titled unless the page title already names it. */
@Composable
internal fun SettingsSection(title: String?, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        if (title != null) SectionTitle(title)
        Column(
            modifier = Modifier.fillMaxWidth().clip(MaterialTheme.shapes.large),
            verticalArrangement = Arrangement.spacedBy(RowGap),
            content = content,
        )
    }
}

@Composable
internal fun SectionTitle(title: String) {
    Text(
        text = title,
        modifier = Modifier
            .padding(start = Spacing.XSmall, bottom = Spacing.Small)
            .semantics { heading() },
        color = MaterialTheme.colorScheme.primary,
        style = MaterialTheme.typography.titleSmall,
    )
}

/** The free-form row of a [SettingsSection]. */
@Composable
internal fun SectionRow(content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .padding(horizontal = Spacing.Medium, vertical = RowPadding),
        verticalArrangement = Arrangement.spacedBy(Spacing.Small),
        content = content,
    )
}

/** A line with a title, an optional summary and an optional control at the end. */
@Composable
internal fun SettingsItem(
    title: String,
    modifier: Modifier = Modifier,
    summary: String? = null,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    destructive: Boolean = false,
    onClick: (() -> Unit)? = null,
    leading: (@Composable () -> Unit)? = icon?.let { { RowIcon(it, destructive) } },
    trailing: (@Composable () -> Unit)? = null,
) {
    val click = if (onClick == null) {
        Modifier
    } else {
        Modifier.clickable(enabled = enabled, onClick = onClick)
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .then(click)
            .then(modifier),
    ) {
        ListItem(
            modifier = Modifier.alpha(if (enabled) 1f else DISABLED_ALPHA),
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            leadingContent = leading,
            supportingContent = summary?.let { { Text(it) } },
            trailingContent = trailing,
        ) {
            Text(
                text = title,
                color = if (destructive) MaterialTheme.colorScheme.error else Color.Unspecified,
            )
        }
    }
}

/** A row that opens a page or a dialog; [value] is its current state, shown before the chevron. */
@Composable
internal fun LinkItem(
    title: String,
    onClick: () -> Unit,
    summary: String? = null,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    destructive: Boolean = false,
    value: (@Composable () -> Unit)? = null,
) {
    SettingsItem(
        title = title,
        summary = summary,
        icon = icon,
        enabled = enabled,
        destructive = destructive,
        onClick = onClick,
        trailing = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.XSmall),
            ) {
                value?.invoke()
                Icon(
                    imageVector = TekitIcons.ChevronRight,
                    contentDescription = null,
                    modifier = Modifier.size(Spacing.IconMedium),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
    )
}

/** A switch row; the whole row toggles it. */
@Composable
internal fun SwitchItem(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    summary: String? = null,
    icon: ImageVector? = null,
    enabled: Boolean = true,
) {
    SettingsItem(
        title = title,
        summary = summary,
        icon = icon,
        enabled = enabled,
        modifier = Modifier.toggleable(
            value = checked,
            enabled = enabled,
            role = Role.Switch,
            onValueChange = onCheckedChange,
        ),
        trailing = { Switch(checked = checked, onCheckedChange = null, enabled = enabled) },
    )
}

/** One label/value line; [monospace] is for addresses and secrets. */
@Composable
internal fun DetailRow(label: String, value: String, monospace: Boolean = false) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .padding(horizontal = Spacing.Medium, vertical = RowPadding),
        horizontalArrangement = Arrangement.spacedBy(Spacing.Medium),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
        )
        SelectionContainer(Modifier.weight(1f)) {
            Text(
                text = value,
                modifier = Modifier.fillMaxWidth(),
                fontFamily = if (monospace) FontFamily.Monospace else null,
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.End,
            )
        }
    }
}

/** The duotone row icon on its tinted tile. */
@Composable
internal fun RowIcon(icon: ImageVector, destructive: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .size(Spacing.AppIcon)
            .clip(MaterialTheme.shapes.medium)
            .background(if (destructive) colors.errorContainer else colors.secondaryContainer),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(Spacing.IconRow),
            tint = if (destructive) colors.onErrorContainer else colors.onSecondaryContainer,
        )
    }
}

/** The icon of a labelled button, followed by the gap to its text. */
@Composable
internal fun ButtonIcon(icon: ImageVector) {
    Icon(
        imageVector = icon,
        contentDescription = null,
        modifier = Modifier.size(Spacing.IconSmall),
    )
    Spacer(Modifier.width(Spacing.Small))
}

/** Secondary explanation under a control. */
@Composable
internal fun Hint(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        modifier = modifier,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall,
    )
}

/** A plain value at the end of a row. */
@Composable
internal fun ValueText(text: String) {
    Text(
        text = text,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.labelLarge,
    )
}

/** A short state at the end of a row; a null [ok] means the state is not known. */
@Composable
internal fun StatusValue(
    ok: Boolean?,
    okText: String = stringResource(R.string.permissions_granted),
    problemText: String = stringResource(R.string.permissions_missing),
    unknownText: String = stringResource(R.string.permissions_unknown),
) {
    Text(
        text = when (ok) {
            true -> okText
            false -> problemText
            null -> unknownText
        },
        color = when (ok) {
            true -> MaterialTheme.colorScheme.primary
            false -> MaterialTheme.colorScheme.error
            null -> MaterialTheme.colorScheme.onSurfaceVariant
        },
        style = MaterialTheme.typography.labelLarge,
    )
}

internal enum class HeroTone { Good, Neutral, Problem }

/** The colored state card at the top of a page, with the action that state calls for. */
@Composable
internal fun HeroCard(
    icon: ImageVector,
    title: String,
    summary: String? = null,
    tone: HeroTone,
    actions: (@Composable RowScope.() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        color = when (tone) {
            HeroTone.Good -> colors.primaryContainer
            HeroTone.Neutral -> colors.surfaceContainerHigh
            HeroTone.Problem -> colors.errorContainer
        },
        contentColor = when (tone) {
            HeroTone.Good -> colors.onPrimaryContainer
            HeroTone.Neutral -> colors.onSurface
            HeroTone.Problem -> colors.onErrorContainer
        },
    ) {
        Column(
            modifier = Modifier.padding(Spacing.Large),
            verticalArrangement = Arrangement.spacedBy(Spacing.Medium),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.Medium),
            ) {
                Icon(icon, contentDescription = null, modifier = Modifier.size(Spacing.IconHero))
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.XSmall)) {
                    Text(title, style = MaterialTheme.typography.headlineSmall)
                    summary?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                }
            }
            if (actions != null) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(Spacing.Small),
                    verticalAlignment = Alignment.CenterVertically,
                    content = actions,
                )
            }
        }
    }
}

/** Explains why daemon-backed controls are disabled and leads to the activation page. */
@Composable
internal fun DaemonNotice(connected: Boolean, onOpenStatus: () -> Unit) {
    if (connected) return
    Surface(
        onClick = onOpenStatus,
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.errorContainer,
    ) {
        Row(
            modifier = Modifier.padding(Spacing.Medium),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.Medium),
        ) {
            Icon(
                imageVector = TekitIcons.Warning,
                contentDescription = null,
                modifier = Modifier.size(Spacing.IconRow),
            )
            Text(
                text = stringResource(R.string.daemon_notice),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium,
            )
            Icon(
                imageVector = TekitIcons.ChevronRight,
                contentDescription = null,
                modifier = Modifier.size(Spacing.IconMedium),
            )
        }
    }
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

private const val DISABLED_ALPHA = 0.38f
internal val RowGap = 2.dp
private val RowPadding = 12.dp
