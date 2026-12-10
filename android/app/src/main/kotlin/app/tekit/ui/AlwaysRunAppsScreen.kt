package app.tekit.ui

import android.content.Context
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tekit.R
import app.tekit.install.toImageBitmap
import app.tekit.state.ConfigViewModel
import app.tekit.state.ProductRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private data class AlwaysRunCandidate(val packageName: String, val label: String, val icon: ImageBitmap?)

/**
 * Chooses which managed apps stay in the system's persistent-app list next to tekit. The choice is
 * `AppConfig.alwaysRunApps`, edited through [ConfigViewModel] like the other system settings.
 */
@Composable
internal fun AlwaysRunAppsScreen(config: ConfigViewModel, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val appState by ProductRuntime.state.collectAsStateWithLifecycle()
    val state by config.state.collectAsStateWithLifecycle()
    var candidates by remember { mutableStateOf<List<AlwaysRunCandidate>?>(null) }
    val managed = appState?.managedApps.orEmpty()
    LaunchedEffect(managed) {
        candidates = withContext(Dispatchers.IO) { loadCandidates(context, managed) }
    }
    BackHandler(onBack = onBack)
    Scaffold(
        modifier = modifier,
        topBar = { DetailTopBar(title = R.string.always_run_apps, onBack = onBack) },
    ) { padding ->
        Box(Modifier.padding(padding)) {
            val apps = candidates
            when {
                apps == null -> Placeholder(stringResource(R.string.managed_apps_loading))
                apps.isEmpty() -> Placeholder(stringResource(R.string.always_run_apps_empty))
                else -> SettingsPage {
                    SettingsSection(stringResource(R.string.always_run_apps_summary)) {
                        for (app in apps) {
                            val checked = app.packageName in state.alwaysRunApps
                            row { shapes ->
                                SegmentedListItem(
                                    checked = checked,
                                    onCheckedChange = { config.setAlwaysRunApp(app.packageName, it) },
                                    shapes = shapes,
                                    colors = rowColors(),
                                    leadingContent = { AppIcon(app.icon, app.label, 40) },
                                    trailingContent = { Checkbox(checked = checked, onCheckedChange = null) },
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

/** The managed packages that are installed, by label. Blocking. */
private fun loadCandidates(context: Context, managed: List<String>): List<AlwaysRunCandidate> {
    val packageManager = context.packageManager
    return managed.mapNotNull { packageName ->
        val info = try {
            packageManager.getApplicationInfo(packageName, 0)
        } catch (failure: PackageManager.NameNotFoundException) {
            return@mapNotNull null
        }
        AlwaysRunCandidate(
            packageName = packageName,
            label = packageManager.getApplicationLabel(info).toString(),
            icon = try {
                packageManager.getApplicationIcon(info).toImageBitmap()
            } catch (failure: RuntimeException) {
                null
            },
        )
    }.sortedBy { it.label.lowercase() }
}
