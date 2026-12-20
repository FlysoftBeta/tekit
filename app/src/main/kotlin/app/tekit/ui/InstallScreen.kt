package app.tekit.ui

import android.content.Intent
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.tekit.primary.apps.PackageVersion
import app.tekit.R
import app.tekit.primary.apps.Split
import app.tekit.primary.apps.SplitKind
import java.util.Locale

/**
 * The whole UI of an opened package file: one centered card over the app that opened it.
 *
 * The icon, name and versions stay in place from the confirmation to the result; only the status
 * area and the buttons change, and the card follows their height with a spring. The card takes its
 * colors from the app's icon. The layout follows the install dialog of InstallerX Revived.
 */
@Composable
internal fun InstallScreen(
    state: InstallUiState,
    selected: Set<String>,
    connected: Boolean,
    outside: Boolean,
    onToggleSplit: (String) -> Unit,
    onResetSplits: () -> Unit,
    onReview: () -> Unit,
    onInstall: () -> Unit,
    onRegister: (() -> Unit)?,
    onConfirmRegistration: () -> Unit,
    onOpenTekit: () -> Unit,
    onLaunch: (Intent) -> Unit,
    onClose: () -> Unit,
) {
    var splitsOpen by rememberSaveable { mutableStateOf(false) }
    val choosing = splitsOpen && state is InstallUiState.Ready
    val working = state is InstallUiState.Working
    BackHandler(enabled = working || choosing) { splitsOpen = false }
    InstallTheme(state.facts?.seed) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(working, choosing) {
                    detectTapGestures {
                        if (choosing) splitsOpen = false else if (!working) onClose()
                    }
                }
                .safeDrawingPadding()
                .padding(Spacing.Large),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                modifier = Modifier
                    .widthIn(max = CardMaxWidth)
                    .fillMaxWidth()
                    // Taps on the card do not reach the backdrop.
                    .pointerInput(Unit) { detectTapGestures {} },
                shape = MaterialTheme.shapes.extraLarge,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
            ) {
                Column(
                    modifier = Modifier
                        .animateContentSize(
                            spring(Spring.DampingRatioLowBouncy, Spring.StiffnessMediumLow),
                        )
                        .heightIn(max = CardMaxHeight)
                        .padding(Spacing.Medium),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (!choosing) {
                        Text(
                            stringResource(if (outside) R.string.apps_tab_outside else R.string.apps_inside_title),
                            style = MaterialTheme.typography.labelLarge,
                        )
                        state.facts?.let { Identity(it) }
                    }
                    // Keyed by stage: a change inside one stage is not a transition.
                    AnimatedContent(
                        targetState = Stage(state, choosing),
                        modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                        transitionSpec = {
                            fadeIn(tween(FADE_IN_MS)) togetherWith fadeOut(tween(FADE_OUT_MS)) using
                                SizeTransform(clip = false) { _, _ -> tween(0) }
                        },
                        contentAlignment = Alignment.TopCenter,
                        contentKey = { it.state::class to it.choosing },
                        label = "status",
                    ) { (shown, choosingShown) ->
                        val facts = shown.facts
                        if (choosingShown && facts != null) {
                            SplitChooser(facts, selected, onToggleSplit)
                        } else {
                            Status(shown, selected, connected, outside, onChooseSplits = { splitsOpen = true })
                        }
                    }
                    if (choosing) {
                        ActionGroup {
                            Action(R.string.install_splits_confirm) { splitsOpen = false }
                            Action(R.string.install_splits_reset, onResetSplits)
                        }
                    } else {
                        Actions(
                            state = state,
                            connected = connected,
                            onInstall = onInstall,
                            onRegister = onRegister,
                            onConfirmRegistration = onConfirmRegistration,
                            onReview = onReview,
                            onChangeSplits = {
                                onReview()
                                splitsOpen = true
                            },
                            onOpenTekit = onOpenTekit,
                            onLaunch = onLaunch,
                            onClose = onClose,
                        )
                    }
                }
            }
        }
    }
}

/** What the card shows above the buttons. */
private data class Stage(val state: InstallUiState, val choosing: Boolean)

/** Icon, name, package and the version change. */
@Composable
private fun Identity(facts: InstallFacts) {
    Image(
        bitmap = facts.icon,
        contentDescription = null,
        modifier = Modifier.size(64.dp).clip(RoundedCornerShape(12.dp)),
    )
    Text(
        text = facts.label,
        modifier = Modifier.basicMarquee(),
        style = MaterialTheme.typography.headlineSmall,
        maxLines = 1,
    )
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Spacing.Small),
    ) {
        InfoLine(stringResource(R.string.install_package_name, facts.packageName))
        VersionChange(facts)
    }
}

@Composable
private fun VersionChange(facts: InstallFacts) {
    val current = facts.current
    if (current == null) {
        InfoLine(versionText(R.string.install_version, facts.version))
        return
    }
    val change = versionChangeOf(facts.version, current)
    val color = if (change == VersionChangeKind.DOWNGRADE) {
        MaterialTheme.colorScheme.error
    } else {
        MaterialTheme.colorScheme.primary
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        InfoLine(versionText(R.string.install_version_old, current))
        Icon(
            imageVector = TekitIcons.ChevronDown,
            contentDescription = null,
            modifier = Modifier.size(24.dp),
            tint = color,
        )
        InfoLine(versionText(change.version, facts.version), color)
    }
}

@Composable
private fun versionText(format: Int, version: PackageVersion): String =
    stringResource(format, version.name, version.code)

@Composable
private fun InfoLine(text: String, color: Color = Color.Unspecified) {
    Text(
        text = text,
        modifier = Modifier.basicMarquee(),
        color = color,
        style = MaterialTheme.typography.bodyMedium,
        maxLines = 1,
    )
}

/** The part between the identity and the buttons, one layout per stage. */
@Composable
private fun Status(
    state: InstallUiState,
    selected: Set<String>,
    connected: Boolean,
    outside: Boolean,
    onChooseSplits: () -> Unit,
) {
    when (state) {
        InstallUiState.Preparing -> Progress(stringResource(R.string.install_preparing))
        is InstallUiState.Ready -> ReadyStatus(state.facts, selected, connected, outside, onChooseSplits)
        is InstallUiState.Installing -> Progress(stringResource(R.string.install_running))
        is InstallUiState.Registering -> Progress(stringResource(R.string.apps_register_running))
        is InstallUiState.Registered -> CenteredText(stringResource(R.string.apps_register_done))
        is InstallUiState.ConfirmRegistration -> CenteredText(
            stringResource(R.string.apps_register_confirm_unknown),
            MaterialTheme.colorScheme.error,
        )
        is InstallUiState.Done -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
            CenteredText(
                stringResource(
                    if (state.restartDevice) R.string.install_done_restart else R.string.install_done,
                ),
            )
            state.warning?.let { CenteredText(it, MaterialTheme.colorScheme.error) }
        }
        is InstallUiState.PreparationFailed -> FailureDetails(R.string.install_failed_title, state.message)
        is InstallUiState.InstallFailed -> FailureDetails(
            if (state.cancelled) null else R.string.install_failed_title,
            state.message,
        )
        is InstallUiState.RegistrationFailed -> FailureDetails(R.string.apps_register_failed_title, state.message)
        is InstallUiState.ProfileInstallUnconfirmed -> CenteredText(
            stringResource(R.string.install_profile_unconfirmed),
            MaterialTheme.colorScheme.error,
        )
        is InstallUiState.OutsideInstallPending -> FailureDetails(R.string.install_pending_title, state.message)
    }
}

@Composable
private fun FailureDetails(title: Int?, message: String) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.Small)) {
        if (title != null) CenteredText(stringResource(title), MaterialTheme.colorScheme.error)
        Surface(
            modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
            shape = RoundedCornerShape(GroupCorner),
            color = MaterialTheme.colorScheme.surfaceContainerHighest,
        ) {
            SelectionContainer(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    text = message,
                    modifier = Modifier.padding(12.dp),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReadyStatus(
    facts: InstallFacts,
    selected: Set<String>,
    connected: Boolean,
    outside: Boolean,
    onChooseSplits: () -> Unit,
) {
    val context = LocalContext.current
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Spacing.Small),
    ) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(Spacing.Small, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(Spacing.Small),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Tag(Formatter.formatFileSize(context, facts.apkSize(selected)))
            val splits = facts.plan.splits.size
            if (splits > 0) {
                Tag(
                    text = stringResource(R.string.install_tag_splits, selected.size, splits),
                    onClick = onChooseSplits,
                )
            }
            if (facts.expansionSize > 0) {
                Tag(
                    stringResource(
                        R.string.install_tag_expansion,
                        Formatter.formatFileSize(context, facts.expansionSize),
                    ),
                )
            }
        }
        MissingSplits(facts, selected)
        when {
            !outside -> CenteredText(stringResource(R.string.install_profile_version_shared))
            facts.outsideVersionUnknown -> CenteredText(stringResource(R.string.install_outside_version_unobserved))
            facts.current != null && facts.current.code != facts.version.code -> {
                CenteredText(stringResource(R.string.apps_register_version_conflict))
            }
        }
        if (versionChangeOf(facts.version, facts.current) == VersionChangeKind.DOWNGRADE) {
            CenteredText(
                stringResource(R.string.install_downgrade_hint),
                MaterialTheme.colorScheme.error,
            )
        }
        if (!connected) {
            CenteredText(stringResource(R.string.install_needs_daemon), MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun Tag(text: String) {
    Surface(
        shape = TagShape,
        color = MaterialTheme.colorScheme.secondaryContainer,
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(TagPadding),
            style = MaterialTheme.typography.labelMedium,
        )
    }
}

/** A tag that opens something; the color and the chevron set it apart. */
@Composable
private fun Tag(text: String, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = TagShape,
        color = MaterialTheme.colorScheme.primaryContainer,
    ) {
        Row(
            modifier = Modifier.padding(TagPadding),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text = text, style = MaterialTheme.typography.labelMedium)
            Icon(
                imageVector = TekitIcons.ChevronDown,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

/** Says which splits the app may not run without. */
@Composable
private fun MissingSplits(facts: InstallFacts, selected: Set<String>) {
    val missing = facts.plan.missing(selected)
    if (SplitKind.ABI in missing) {
        CenteredText(
            stringResource(R.string.install_splits_missing_abi),
            MaterialTheme.colorScheme.error,
        )
    }
    if (SplitKind.DENSITY in missing) {
        CenteredText(
            stringResource(R.string.install_splits_missing_density),
            MaterialTheme.colorScheme.error,
        )
    }
}

/** Every split of the bundle by kind; the list scrolls inside the card. */
@Composable
private fun SplitChooser(facts: InstallFacts, selected: Set<String>, onToggle: (String) -> Unit) {
    val context = LocalContext.current
    val groups = remember(facts) { facts.plan.splits.groupBy { it.kind } }
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.Small)) {
        Text(
            text = stringResource(R.string.install_splits_title),
            modifier = Modifier.fillMaxWidth(),
            style = MaterialTheme.typography.headlineSmall,
            textAlign = TextAlign.Center,
        )
        CenteredText(
            stringResource(
                R.string.install_splits_summary,
                selected.size,
                facts.plan.splits.size,
                Formatter.formatFileSize(context, facts.apkSize(selected)),
            ),
        )
        MissingSplits(facts, selected)
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .clip(RoundedCornerShape(GroupCorner)),
            verticalArrangement = Arrangement.spacedBy(Spacing.XSmall),
        ) {
            groups.forEach { (kind, splits) ->
                item(key = kind.name) {
                    Text(
                        text = stringResource(kind.title),
                        modifier = Modifier.padding(
                            start = Spacing.Small,
                            top = Spacing.Small,
                            bottom = Spacing.XSmall,
                        ),
                        color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
                items(splits, key = { "split:${it.name}" }) { split ->
                    SplitRow(
                        split = split,
                        size = Formatter.formatFileSize(context, facts.splitSizes.getValue(split.name)),
                        checked = split.name in selected,
                        onToggle = { onToggle(split.name) },
                    )
                }
            }
        }
    }
}

@Composable
private fun SplitRow(split: Split, size: String, checked: Boolean, onToggle: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(4.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .toggleable(value = checked, role = Role.Checkbox, onValueChange = { onToggle() })
                .padding(horizontal = 12.dp, vertical = Spacing.Small),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(checked = checked, onCheckedChange = null)
            Column(Modifier.weight(1f)) {
                Text(text = splitTitle(split), style = MaterialTheme.typography.bodyLarge)
                val owner = split.owner.takeIf { it.isNotEmpty() }
                    ?.let { stringResource(R.string.install_split_owner, it) }
                val support =
                    if (split.supported) null else stringResource(R.string.install_split_unsupported)
                Text(
                    text = listOfNotNull(size, owner, support).joinToString(" · "),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun splitTitle(split: Split): String = when (split.kind) {
    SplitKind.DENSITY ->
        stringResource(R.string.install_split_density, split.qualifier, split.densityDpi ?: 0)
    SplitKind.LANGUAGE -> stringResource(
        R.string.install_split_language,
        Locale.forLanguageTag(split.qualifier.replace('_', '-')).displayName,
        split.qualifier,
    )
    SplitKind.FEATURE, SplitKind.ABI, SplitKind.OTHER -> split.qualifier
}

private val SplitKind.title: Int
    get() = when (this) {
        SplitKind.FEATURE -> R.string.install_splits_feature
        SplitKind.ABI -> R.string.install_splits_abi
        SplitKind.DENSITY -> R.string.install_splits_density
        SplitKind.LANGUAGE -> R.string.install_splits_language
        SplitKind.OTHER -> R.string.install_splits_other
    }

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun Progress(text: String) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        CenteredText(text)
        LinearWavyProgressIndicator(Modifier.fillMaxWidth())
    }
}

@Composable
private fun CenteredText(text: String, color: Color = Color.Unspecified) {
    Text(
        text = text,
        modifier = Modifier.fillMaxWidth(),
        color = color,
        style = MaterialTheme.typography.bodyMedium,
        textAlign = TextAlign.Center,
    )
}

/** Buttons for the current stage. */
@Composable
private fun Actions(
    state: InstallUiState,
    connected: Boolean,
    onInstall: () -> Unit,
    onRegister: (() -> Unit)?,
    onConfirmRegistration: () -> Unit,
    onReview: () -> Unit,
    onChangeSplits: () -> Unit,
    onOpenTekit: () -> Unit,
    onLaunch: (Intent) -> Unit,
    onClose: () -> Unit,
) {
    if (state is InstallUiState.Working) return
    ActionGroup {
        when (state) {
            InstallUiState.Preparing -> Action(R.string.cancel, onClose)
            is InstallUiState.Ready -> {
                if (connected) {
                    Action(versionChangeOf(state.facts.version, state.facts.current).action, onInstall)
                    onRegister?.let { Action(R.string.apps_register, it) }
                } else {
                    Action(R.string.install_open_tekit, onOpenTekit)
                }
                Action(R.string.cancel, onClose)
            }
            is InstallUiState.ConfirmRegistration -> {
                if (connected) Action(R.string.apps_register_confirm_action, onConfirmRegistration)
                Action(R.string.cancel, onReview)
            }
            is InstallUiState.Registered -> {
                Action(R.string.apps_review_package, onReview)
                Action(R.string.install_finish, onClose)
            }
            is InstallUiState.Done -> {
                state.launch?.let { launch -> Action(R.string.install_open_app) { onLaunch(launch) } }
                Action(R.string.install_finish, onClose)
            }
            is InstallUiState.InstallFailed -> {
                if (connected) {
                    Action(R.string.install_retry, onInstall)
                    if (onRegister != null) Action(R.string.apps_review_package, onReview)
                }
                if (state.facts.plan.splits.isNotEmpty()) {
                    Action(R.string.install_splits_change, onChangeSplits)
                }
                Action(R.string.install_close, onClose)
            }
            is InstallUiState.RegistrationFailed -> {
                if (connected && onRegister != null) {
                    Action(R.string.install_retry, onRegister)
                    Action(R.string.apps_review_package, onReview)
                }
                if (state.facts.plan.splits.isNotEmpty()) {
                    Action(R.string.install_splits_change, onChangeSplits)
                }
                Action(R.string.install_close, onClose)
            }
            is InstallUiState.PreparationFailed, is InstallUiState.OutsideInstallPending ->
                Action(R.string.install_close, onClose)
            is InstallUiState.ProfileInstallUnconfirmed -> Action(R.string.install_finish, onClose)
            is InstallUiState.Working -> Unit
        }
    }
}

/** Buttons as one rounded group. */
@Composable
private fun ActionGroup(content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier.clip(RoundedCornerShape(GroupCorner)),
        verticalArrangement = Arrangement.spacedBy(Spacing.XSmall),
        content = content,
    )
}

@Composable
private fun Action(label: Int, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(4.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        ),
        contentPadding = PaddingValues(Spacing.Medium),
    ) {
        Text(stringResource(label))
    }
}

/** How the opened version relates to the installed one, with the texts that say so. */
internal enum class VersionChangeKind(val version: Int, val action: Int) {
    NEW(R.string.install_version, R.string.install_action_install),
    UPGRADE(R.string.install_version_upgrade, R.string.install_action_upgrade),
    REINSTALL(R.string.install_version_reinstall, R.string.install_action_reinstall),
    DOWNGRADE(R.string.install_version_downgrade, R.string.install_action_downgrade),
}

internal fun versionChangeOf(version: PackageVersion, current: PackageVersion?): VersionChangeKind {
    if (current == null) return VersionChangeKind.NEW
    return when {
        version.code > current.code -> VersionChangeKind.UPGRADE
        version.code == current.code -> VersionChangeKind.REINSTALL
        else -> VersionChangeKind.DOWNGRADE
    }
}

/** The theme of the App until an icon is known, then a scheme built from the icon's color. */
@Composable
private fun InstallTheme(seed: Int?, content: @Composable () -> Unit) {
    TekitTheme {
        val dark = isSystemInDarkTheme()
        val scheme: ColorScheme? = remember(seed, dark) { seed?.let { seededColorScheme(it, dark) } }
        MaterialTheme(colorScheme = scheme ?: MaterialTheme.colorScheme, content = content)
    }
}

private val CardMaxWidth = 400.dp
private val CardMaxHeight = 650.dp
private val GroupCorner = 12.dp
private val TagShape = RoundedCornerShape(8.dp)
private val TagPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp)
private const val FADE_IN_MS = 300
private const val FADE_OUT_MS = 150
