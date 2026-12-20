package app.tekit.ui

import android.graphics.BitmapFactory
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.tekit.primary.mdm.ApiClient
import app.tekit.R
import app.tekit.primary.apps.SystemApp
import app.tekit.primary.apps.SystemAppStatus
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The OEM application catalogue of the system tab.
 *
 * Rows come from `mdm.apps`; the list is a [LazyColumn] because the catalogue can hold hundreds of
 * entries and must not be composed at once. The status of a row decides its one action.
 */
@Composable
internal fun SystemAppsScreen(
    connected: Boolean,
    apps: List<SystemApp>,
    loading: Boolean,
    error: String?,
    busyPackages: Set<String>,
    pageBusy: Boolean,
    update: AppListUpdateState,
    onReload: () -> Unit,
    onOpenStatus: () -> Unit,
    onInstall: (SystemApp) -> Unit,
    onUpdate: (SystemApp) -> Unit,
    onUninstall: (SystemApp) -> Unit,
) {
    var confirmUninstall by remember(apps) { mutableStateOf<SystemApp?>(null) }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        LazyColumn(
            modifier = Modifier.widthIn(max = PageMaxWidth).fillMaxSize(),
            contentPadding = PaddingValues(
                start = Spacing.Medium,
                end = Spacing.Medium,
                top = Spacing.XSmall,
                bottom = Spacing.Large,
            ),
            verticalArrangement = Arrangement.spacedBy(Spacing.Small),
        ) {
            if (!connected) {
                item(key = "daemon") {
                    DaemonNotice(connected = false, onOpenStatus = onOpenStatus)
                }
            }
            if (update == AppListUpdateState.PlanExpired) {
                item(key = "expired-plan") {
                    AppListOutcome(stringResource(R.string.apps_update_list_plan_expired), failed = true)
                }
            }
            if (connected) {
                appListOutcome(update)?.let { (message, failed) ->
                    item(key = "update") { AppListOutcome(message = message, failed = failed) }
                }
                error?.let { message ->
                    item(key = "error") { SystemAppsError(message, onReload) }
                }
                when {
                    loading && apps.isEmpty() -> item(key = "loading") { LoadingSystemApps() }
                    apps.isEmpty() && error == null -> item(key = "empty") { EmptySystemApps() }
                    apps.isNotEmpty() -> items(apps, key = { it.row.packageName }) { app ->
                        SystemAppRow(
                            app = app,
                            enabled = connected && !pageBusy && busyPackages.isEmpty(),
                            busy = app.row.packageName in busyPackages,
                            onInstall = { onInstall(app) },
                            onUpdate = { onUpdate(app) },
                            onUninstall = { confirmUninstall = app },
                        )
                    }
                }
            }
        }
    }
    confirmUninstall?.let { app ->
        ConfirmDialog(
            title = stringResource(R.string.apps_system_uninstall_title, app.displayName()),
            text = stringResource(
                R.string.apps_system_uninstall_text,
                app.displayName(),
                app.row.packageName,
            ),
            confirmLabel = stringResource(R.string.apps_uninstall),
            destructive = true,
            onConfirm = {
                confirmUninstall = null
                onUninstall(app)
            },
            onDismiss = { confirmUninstall = null },
        )
    }
}

/** The terminal outcome of the last list update; the two running states show in the top bar. */
private fun appListOutcome(update: AppListUpdateState): Pair<String, Boolean>? = when (update) {
    is AppListUpdateState.Done -> update.message to false
    is AppListUpdateState.Failed -> update.message to true
    else -> null
}

/** One catalogue row: name, package, catalogue and installed versions, status and its action. */
@Composable
private fun SystemAppRow(
    app: SystemApp,
    enabled: Boolean,
    busy: Boolean,
    onInstall: () -> Unit,
    onUpdate: () -> Unit,
    onUninstall: () -> Unit,
) {
    val row = app.row
    val name = app.displayName()
    SettingsSection(title = null) {
        SectionRow {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Spacing.Medium),
            ) {
                SystemAppIcon(app)
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(Spacing.XSmall),
                ) {
                    Text(
                        text = name,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        text = row.packageName,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        text = stringResource(
                            R.string.apps_system_catalog_version,
                            versionValue(row.versionName, row.versionCode.toLong()),
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        text = stringResource(
                            R.string.apps_system_installed_version,
                            installedVersion(app),
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        text = statusLabel(app.status),
                        color = statusColor(app.status),
                        style = MaterialTheme.typography.labelMedium,
                    )
                    if (app.status == SystemAppStatus.INVALID && app.installedVersionCode == null) {
                        Hint(stringResource(R.string.apps_system_invalid_reason))
                    }
                }
                if (busy) {
                    CircularProgressIndicator(Modifier.size(Spacing.Large), strokeWidth = 2.dp)
                } else {
                    SystemAppAction(
                        status = app.status,
                        installed = app.installedVersionCode != null,
                        enabled = enabled,
                        onInstall = onInstall,
                        onUpdate = onUpdate,
                        onUninstall = onUninstall,
                    )
                }
            }
        }
    }
}

/** The single action a status allows; an incomplete row without the package cannot be installed. */
@Composable
private fun SystemAppAction(
    status: SystemAppStatus,
    installed: Boolean,
    enabled: Boolean,
    onInstall: () -> Unit,
    onUpdate: () -> Unit,
    onUninstall: () -> Unit,
) {
    val compact = PaddingValues(horizontal = Spacing.Medium, vertical = Spacing.Small)
    when {
        status == SystemAppStatus.NOT_INSTALLED -> Button(
            onClick = onInstall,
            enabled = enabled,
            contentPadding = compact,
        ) {
            Text(stringResource(R.string.apps_system_install))
        }
        status == SystemAppStatus.UPDATE_AVAILABLE -> Button(
            onClick = onUpdate,
            enabled = enabled,
            contentPadding = compact,
        ) {
            Text(stringResource(R.string.apps_system_update))
        }
        status == SystemAppStatus.INVALID && !installed -> Button(
            onClick = onInstall,
            enabled = false,
            contentPadding = compact,
        ) {
            Text(stringResource(R.string.apps_system_install))
        }
        else -> IconButton(onClick = onUninstall, enabled = enabled) {
            Icon(
                imageVector = TekitIcons.Delete,
                contentDescription = stringResource(R.string.apps_uninstall),
            )
        }
    }
}

@Composable
private fun AppListOutcome(message: String, failed: Boolean) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = if (failed) {
            MaterialTheme.colorScheme.errorContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        },
    ) {
        SelectionContainer {
            Text(
                text = message,
                modifier = Modifier.padding(horizontal = Spacing.Medium, vertical = Spacing.Small),
                color = if (failed) {
                    MaterialTheme.colorScheme.onErrorContainer
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

@Composable
private fun SystemAppsError(error: String, onReload: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.errorContainer,
    ) {
        Column(
            modifier = Modifier.padding(Spacing.Medium),
            verticalArrangement = Arrangement.spacedBy(Spacing.Small),
        ) {
            Text(
                text = stringResource(R.string.apps_system_error, error),
                color = MaterialTheme.colorScheme.onErrorContainer,
                style = MaterialTheme.typography.bodyMedium,
            )
            TextButton(onClick = onReload) {
                Text(
                    text = stringResource(R.string.apps_system_retry),
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
        }
    }
}

@Composable
private fun LoadingSystemApps() {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = Spacing.Large),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircularProgressIndicator(Modifier.size(Spacing.IconMedium), strokeWidth = 2.dp)
        Spacer(Modifier.width(Spacing.Small))
        Text(
            text = stringResource(R.string.apps_system_loading),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

@Composable
private fun EmptySystemApps() {
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 64.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            imageVector = TekitIcons.Apps,
            contentDescription = null,
            modifier = Modifier.size(64.dp),
            tint = MaterialTheme.colorScheme.primary,
        )
        Text(
            text = stringResource(R.string.apps_system_empty),
            modifier = Modifier.padding(top = Spacing.Medium, bottom = Spacing.XSmall),
            style = MaterialTheme.typography.titleMedium,
        )
        Text(
            text = stringResource(R.string.apps_system_empty_hint),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun statusLabel(status: SystemAppStatus): String = stringResource(
    when (status) {
        SystemAppStatus.INSTALLED -> R.string.apps_system_status_installed
        SystemAppStatus.UPDATE_AVAILABLE -> R.string.apps_system_status_update
        SystemAppStatus.NOT_INSTALLED -> R.string.apps_system_status_missing
        SystemAppStatus.VERSION_AHEAD -> R.string.apps_system_status_ahead
        SystemAppStatus.INVALID -> R.string.apps_system_status_invalid
    },
)

@Composable
private fun statusColor(status: SystemAppStatus): Color = when (status) {
    SystemAppStatus.INSTALLED -> MaterialTheme.colorScheme.primary
    SystemAppStatus.UPDATE_AVAILABLE -> MaterialTheme.colorScheme.tertiary
    SystemAppStatus.VERSION_AHEAD, SystemAppStatus.NOT_INSTALLED ->
        MaterialTheme.colorScheme.onSurfaceVariant
    SystemAppStatus.INVALID -> MaterialTheme.colorScheme.error
}

/** "name (code)", or just the code when the catalogue row has no version name. */
@Composable
private fun versionValue(name: String, code: Long): String =
    if (name.isBlank()) {
        code.toString()
    } else {
        stringResource(R.string.apps_system_version_value, name, code)
    }

@Composable
private fun installedVersion(app: SystemApp): String {
    val code = app.installedVersionCode ?: return stringResource(R.string.apps_not_installed)
    return versionValue(app.installedVersionName.orEmpty(), code)
}

/** The catalogue icon, or the name's first letter until the HTTP load succeeds. */
@Composable
private fun SystemAppIcon(app: SystemApp) {
    val url = app.row.iconUrl?.takeIf { it.isNotBlank() }
    var icon by remember(url) { mutableStateOf(SystemAppIcons.cached(url)) }
    LaunchedEffect(url) {
        if (url != null && icon == null) icon = SystemAppIcons.load(url)
    }
    AppIcon(icon = icon, label = app.displayName(), size = 40)
}

/**
 * A small in-memory cache for the catalogue icons. Icons are sampled to at most
 * [MAX_DECODE_SIZE] pixels and the cache is dropped once it holds [CACHE_LIMIT] entries; a failed
 * URL is not retried for the rest of the process.
 */
private object SystemAppIcons {
    private const val MAX_BYTES = 512 * 1024
    private const val MAX_DECODE_SIZE = 128
    private const val CACHE_LIMIT = 128

    private val icons = ConcurrentHashMap<String, ImageBitmap>()
    private val failed = ConcurrentHashMap.newKeySet<String>()
    private val api = ApiClient()

    fun cached(url: String?): ImageBitmap? = url?.let { icons[it] }

    suspend fun load(url: String): ImageBitmap? {
        icons[url]?.let { return it }
        if (url in failed) return null
        val icon = try {
            val bytes = withContext(Dispatchers.IO) { api.getBytes(url, MAX_BYTES) }
            withContext(Dispatchers.Default) { decode(bytes) }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            failed += url
            return null
        } ?: return null
        if (icons.size >= CACHE_LIMIT) icons.clear()
        icons[url] = icon
        return icon
    }

    private fun decode(bytes: ByteArray): ImageBitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > MAX_DECODE_SIZE) {
            sample *= 2
        }
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.asImageBitmap()
    }
}
