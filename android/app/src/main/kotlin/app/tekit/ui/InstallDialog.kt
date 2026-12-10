package app.tekit.ui

import android.text.format.Formatter
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.tekit.R
import app.tekit.install.LocalApk
import app.tekit.install.LocalSplit
import app.tekit.install.SplitKind
import app.tekit.state.InstalledVersion
import app.tekit.state.LocalInstallState

private enum class VersionChange(@StringRes val chip: Int, @StringRes val action: Int) {
    NEW(R.string.install_chip_new, R.string.install_action_install),
    UPGRADE(R.string.install_chip_upgrade, R.string.install_action_update),
    DOWNGRADE(R.string.install_chip_downgrade, R.string.install_action_downgrade),
    SAME(R.string.install_chip_same, R.string.install_action_reinstall),
}

/** The staging progress and the install/update confirmation of a local APK or bundle. */
@Composable
internal fun LocalInstallDialog(state: LocalInstallState, onConfirm: (List<LocalSplit>) -> Unit, onCancel: () -> Unit) {
    when (state) {
        LocalInstallState.Idle -> Unit
        LocalInstallState.Staging -> InstallCard(onDismiss = {}) {
            CircularProgressIndicator(Modifier.size(40.dp))
            Text(
                text = stringResource(R.string.install_staging),
                modifier = Modifier.padding(top = 16.dp),
                style = MaterialTheme.typography.bodyLarge,
            )
        }
        is LocalInstallState.Confirm -> InstallConfirm(state.apk, state.installed, false, onConfirm, onCancel)
        is LocalInstallState.Installing -> InstallConfirm(state.apk, state.installed, true, {}, {})
    }
}

@Composable
private fun InstallConfirm(
    apk: LocalApk,
    installed: InstalledVersion?,
    installing: Boolean,
    onConfirm: (List<LocalSplit>) -> Unit,
    onCancel: () -> Unit,
) {
    val context = LocalContext.current
    val selected = remember(apk) { mutableStateListOf<LocalSplit>().apply { addAll(apk.splits.filter { it.recommended }) } }
    val change = when {
        installed == null -> VersionChange.NEW
        apk.versionCode > installed.versionCode -> VersionChange.UPGRADE
        apk.versionCode < installed.versionCode -> VersionChange.DOWNGRADE
        else -> VersionChange.SAME
    }
    val size = apk.base.length() + selected.sumOf { it.size }
    val accent = MaterialTheme.colorScheme.primary
    InstallCard(onDismiss = { if (!installing) onCancel() }) {
        AppIcon(apk)
        Text(
            text = apk.name,
            modifier = Modifier.padding(top = 16.dp),
            style = MaterialTheme.typography.headlineSmall,
            textAlign = TextAlign.Center,
        )
        Column(
            modifier = Modifier.padding(top = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(stringResource(R.string.install_package, apk.packageName), style = MaterialTheme.typography.bodyLarge)
            val newVersion = "${apk.versionName} (${apk.versionCode})"
            Text(
                text = buildAnnotatedString {
                    append(stringResource(R.string.install_version))
                    if (installed != null) {
                        append("${installed.versionName} (${installed.versionCode})")
                        append("  ▸  ")
                    }
                    if (change == VersionChange.SAME) {
                        append(newVersion)
                    } else {
                        withStyle(SpanStyle(color = accent)) { append(newVersion) }
                    }
                },
                style = MaterialTheme.typography.bodyLarge,
                textAlign = TextAlign.Center,
            )
            Text(
                text = buildAnnotatedString {
                    append(stringResource(R.string.install_size))
                    withStyle(SpanStyle(color = accent)) { append(Formatter.formatFileSize(context, size)) }
                },
                style = MaterialTheme.typography.bodyLarge,
            )
        }
        Surface(
            modifier = Modifier.padding(top = 12.dp),
            shape = CircleShape,
            color = MaterialTheme.colorScheme.secondaryContainer,
        ) {
            Text(
                text = stringResource(change.chip),
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Medium,
            )
        }
        if (apk.splits.isNotEmpty()) {
            SplitList(apk.splits, selected, enabled = !installing)
        }
        Spacer(Modifier.height(20.dp))
        Button(
            onClick = { onConfirm(apk.splits.filter { it in selected }) },
            enabled = !installing,
            modifier = Modifier.fillMaxWidth().height(56.dp),
            shape = RoundedCornerShape(16.dp),
        ) {
            if (installing) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                Text(stringResource(R.string.install_running), modifier = Modifier.padding(start = 12.dp))
            } else {
                Text(stringResource(change.action), style = MaterialTheme.typography.titleMedium)
            }
        }
        FilledTonalButton(
            onClick = onCancel,
            enabled = !installing,
            modifier = Modifier.padding(top = 8.dp).fillMaxWidth().height(56.dp),
            shape = RoundedCornerShape(16.dp),
        ) {
            Text(stringResource(R.string.cancel), style = MaterialTheme.typography.titleMedium)
        }
    }
}

@Composable
private fun AppIcon(apk: LocalApk) {
    val modifier = Modifier
        .size(88.dp)
        .clip(RoundedCornerShape(22.dp))
    val icon = apk.icon
    if (icon != null) {
        Image(bitmap = icon, contentDescription = null, modifier = modifier)
    } else {
        Box(modifier.background(MaterialTheme.colorScheme.surfaceVariant))
    }
}

@Composable
private fun SplitList(splits: List<LocalSplit>, selected: MutableList<LocalSplit>, enabled: Boolean) {
    val context = LocalContext.current
    Text(
        text = stringResource(R.string.install_splits, selected.size, splits.size),
        modifier = Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 4.dp),
        style = MaterialTheme.typography.titleSmall,
    )
    Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.fillMaxWidth().heightIn(max = 240.dp).verticalScroll(rememberScrollState())) {
            for (split in splits) {
                val checked = split in selected
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = enabled) { if (checked) selected.remove(split) else selected.add(split) }
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked = checked, onCheckedChange = null, enabled = enabled, modifier = Modifier.padding(8.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = split.name,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = stringResource(split.kind.label()) + " · " + Formatter.formatFileSize(context, split.size),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@StringRes
private fun SplitKind.label(): Int = when (this) {
    SplitKind.ABI -> R.string.install_split_abi
    SplitKind.DENSITY -> R.string.install_split_density
    SplitKind.LANGUAGE -> R.string.install_split_language
    SplitKind.OTHER -> R.string.install_split_other
}

@Composable
private fun InstallCard(onDismiss: () -> Unit, content: @Composable () -> Unit) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier = Modifier.fillMaxWidth(0.9f).widthIn(max = 460.dp),
            shape = RoundedCornerShape(32.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                content()
            }
        }
    }
}
