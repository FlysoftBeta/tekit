package app.tekit

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Checkbox
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tekit.protocol.RpcException
import app.tekit.ui.DetailTopBar
import app.tekit.ui.MessageBanner
import app.tekit.ui.SettingsPage
import app.tekit.ui.SettingsSection
import app.tekit.ui.rowColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** An installed package the user can move into or out of the managed set. */
private data class ManagedCandidate(val packageName: String, val label: String, val icon: ImageBitmap?)

/**
 * Lets the user force installed packages into or out of `AppState.managedApps`, for a state that no
 * longer matches the device (a cross-version upgrade, a damaged tekit). Only the App's ownership
 * changes; the OEM rows are left to the startup reconcile.
 */
@Composable
internal fun ManagedAppsScreen(onBack: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val appState by ProductRuntime.state.collectAsStateWithLifecycle()
    val busy by ManagedApps.busy.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var candidates by remember { mutableStateOf<List<ManagedCandidate>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val managed = appState?.managedApps.orEmpty().toSet()
    LaunchedEffect(Unit) {
        candidates = withContext(Dispatchers.IO) { loadCandidates(context, managed) }
    }
    // Managed packages first, in the order the list was loaded so a toggle does not move its row.
    val ordered = remember(candidates) {
        candidates?.sortedWith(compareBy({ it.packageName !in managed }, { it.label.lowercase() }))
    }
    BackHandler(onBack = onBack)
    Scaffold(
        modifier = modifier,
        topBar = { DetailTopBar(title = R.string.managed_apps, onBack = onBack) },
    ) { padding ->
        Box(Modifier.padding(padding)) {
            when {
                ordered == null -> Placeholder(stringResource(R.string.managed_apps_loading))
                ordered.isEmpty() -> Placeholder(stringResource(R.string.managed_apps_empty))
                else -> SettingsPage {
                    error?.let { message ->
                        MessageBanner(onDismiss = { error = null }, error = true) { Text(message) }
                    }
                    SettingsSection(stringResource(R.string.managed_apps_summary)) {
                        for (app in ordered) {
                            val checked = app.packageName in managed
                            val enabled = appState != null && app.packageName !in busy
                            val toggle = { value: Boolean ->
                                scope.launch {
                                    try {
                                        ManagedApps.setManaged(app.packageName, value)
                                    } catch (failure: RpcException) {
                                        error = failure.message ?: failure.code.name
                                    }
                                }
                                Unit
                            }
                            row { shapes ->
                                SegmentedListItem(
                                    checked = checked,
                                    onCheckedChange = toggle,
                                    enabled = enabled,
                                    shapes = shapes,
                                    colors = rowColors(),
                                    leadingContent = { AppIcon(app.icon, app.label, 40) },
                                    trailingContent = { Checkbox(checked = checked, onCheckedChange = null, enabled = enabled) },
                                    supportingContent = { Text(app.packageName) },
                                ) {
                                    Text(app.label)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Installed user packages and every managed package that is still installed, without tekit. Blocking. */
private fun loadCandidates(context: Context, managed: Set<String>): List<ManagedCandidate> {
    val packageManager = context.packageManager
    val installed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        packageManager.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0))
    } else {
        @Suppress("DEPRECATION")
        packageManager.getInstalledApplications(0)
    }
    return installed
        .filter { info ->
            info.packageName != context.packageName &&
                (info.flags and ApplicationInfo.FLAG_SYSTEM == 0 || info.packageName in managed)
        }
        .map { info ->
            ManagedCandidate(
                packageName = info.packageName,
                label = packageManager.getApplicationLabel(info).toString(),
                icon = try {
                    packageManager.getApplicationIcon(info).toImageBitmap()
                } catch (failure: RuntimeException) {
                    null
                },
            )
        }
}
