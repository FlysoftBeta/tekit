package app.tekit.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Environment
import android.provider.Settings
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.InsertDriveFile
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material3.Button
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import app.tekit.R
import app.tekit.protocol.describe
import java.io.File
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The App's own file browser. The system document picker cannot be used on the target ROM, so
 * this dialog lists external storage directly with the Android 9 storage permission.
 */
@Composable
internal fun FilePickerDialog(
    title: String,
    accept: (name: String) -> Boolean,
    onDismiss: () -> Unit,
    onPick: (File) -> Unit,
    initialDirectory: File? = null,
) {
    val context = LocalContext.current
    var granted by remember { mutableStateOf(hasReadPermission(context)) }
    var currentDir by remember { mutableStateOf(initialDirectory ?: defaultDirectory()) }
    var entries by remember { mutableStateOf<List<File>>(emptyList()) }
    var selected by remember { mutableStateOf<File?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { result ->
        granted = result
    }
    LaunchedEffect(Unit) {
        if (!granted) permission.launch(Manifest.permission.READ_EXTERNAL_STORAGE)
    }
    LaunchedEffect(currentDir, granted) {
        if (!granted) return@LaunchedEffect
        loading = true
        try {
            val listed = withContext(Dispatchers.IO) { listDirectory(currentDir, accept) }
            if (listed == null) {
                entries = emptyList()
                error = currentDir.absolutePath
            } else {
                entries = listed
                error = null
            }
        } catch (failure: SecurityException) {
            entries = emptyList()
            error = "${currentDir.absolutePath}: ${failure.describe()}"
        } finally {
            loading = false
        }
    }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.92f)
                .widthIn(max = PageMaxWidth)
                .heightIn(max = 680.dp),
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(
                        start = Spacing.Large,
                        end = 12.dp,
                        top = Spacing.Medium,
                        bottom = Spacing.Medium,
                    ),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = title,
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.headlineSmall,
                    )
                    IconButton(onClick = onDismiss) {
                        Icon(
                            imageVector = Icons.Outlined.Close,
                            contentDescription = stringResource(R.string.cancel),
                        )
                    }
                }
                if (!granted) {
                    PermissionRequired(
                        onRequest = { permission.launch(Manifest.permission.READ_EXTERNAL_STORAGE) },
                        onSettings = { openAppSettings(context) },
                    )
                    return@Column
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = { currentDir.parentFile?.let { currentDir = it } },
                        enabled = currentDir.parentFile != null,
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.ArrowUpward,
                            contentDescription = stringResource(R.string.file_picker_up),
                        )
                    }
                    Text(
                        text = currentDir.absolutePath,
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                LazyColumn(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(end = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    if (loading) {
                        item { Text(stringResource(R.string.file_picker_loading), Modifier.padding(12.dp)) }
                    }
                    error?.let { message ->
                        item {
                            Text(
                                text = stringResource(R.string.file_picker_error, message),
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.padding(12.dp),
                            )
                        }
                    }
                    if (!loading && error == null && entries.isEmpty()) {
                        item { Text(stringResource(R.string.file_picker_empty), Modifier.padding(12.dp)) }
                    }
                    items(entries, key = { it.absolutePath }) { entry ->
                        FileRow(
                            file = entry,
                            selected = entry == selected,
                            onClick = {
                                if (entry.isDirectory) {
                                    currentDir = entry
                                    selected = null
                                } else {
                                    selected = entry
                                }
                            },
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp, end = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(Spacing.Small),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = selected?.name ?: stringResource(R.string.file_picker_none),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
                    Button(
                        onClick = { selected?.let(onPick) },
                        enabled = selected != null,
                    ) {
                        Text(stringResource(R.string.file_picker_select))
                    }
                }
            }
        }
    }
}

@Composable
private fun FileRow(file: File, selected: Boolean, onClick: () -> Unit) {
    val context = LocalContext.current
    val background = if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.large)
            .background(background)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            imageVector = if (file.isDirectory) {
                Icons.Outlined.Folder
            } else {
                Icons.AutoMirrored.Outlined.InsertDriveFile
            },
            contentDescription = null,
            modifier = Modifier.size(24.dp),
            tint = MaterialTheme.colorScheme.primary,
        )
        Column(Modifier.weight(1f)) {
            Text(file.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (file.isFile) {
                val size = Formatter.formatFileSize(context, file.length())
                val date = DateFormat.getDateTimeInstance().format(Date(file.lastModified()))
                Text(
                    text = stringResource(R.string.file_picker_entry_detail, size, date),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun PermissionRequired(onRequest: () -> Unit, onSettings: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().padding(Spacing.Medium),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = stringResource(R.string.file_picker_permission_hint),
            style = MaterialTheme.typography.bodyMedium,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.Small)) {
            Button(onClick = onRequest) { Text(stringResource(R.string.file_picker_grant)) }
            TextButton(onClick = onSettings) { Text(stringResource(R.string.file_picker_app_settings)) }
        }
        Text(
            text = Environment.getExternalStorageDirectory().absolutePath,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
        )
    }
}

private fun hasReadPermission(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) ==
        PackageManager.PERMISSION_GRANTED

private fun defaultDirectory(): File =
    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        .takeIf { it.isDirectory }
        ?: Environment.getExternalStorageDirectory()

/** The accepted children of [directory], or null when the directory cannot be listed. */
private fun listDirectory(directory: File, accept: (String) -> Boolean): List<File>? =
    directory.listFiles()
        ?.asSequence()
        ?.filter { !it.name.startsWith(".") }
        ?.filter { it.isDirectory || (it.isFile && accept(it.name)) }
        ?.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))
        ?.toList()

private fun openAppSettings(context: Context) {
    val intent = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", context.packageName, null),
    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    context.startActivity(intent)
}
