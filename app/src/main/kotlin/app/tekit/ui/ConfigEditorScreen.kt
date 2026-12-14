package app.tekit.ui

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.tekit.R
import app.tekit.mihomo.MihomoCore
import app.tekit.protocol.describe
import app.tekit.vpn.ConfigEntry
import app.tekit.vpn.MihomoConfigStore
import app.tekit.vpn.ProfileStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class ConfigNode(
    val entry: ConfigEntry,
    val children: List<ConfigNode>,
)

private data class NameRequest(
    @StringRes val title: Int,
    val initial: String,
    @StringRes val confirm: Int,
    val onConfirm: (String) -> Unit,
)

@Composable
internal fun ConfigEditorScreen(onBack: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val store = remember(context) { MihomoConfigStore(ProfileStore(context).homeDir) }
    val scope = rememberCoroutineScope()

    var tree by remember { mutableStateOf<List<ConfigNode>>(emptyList()) }
    var expanded by remember { mutableStateOf<Set<String>>(emptySet()) }
    var treeLoading by remember { mutableStateOf(true) }
    var treeError by remember { mutableStateOf<String?>(null) }
    var selected by remember { mutableStateOf<String?>(null) }
    // One state per opened file, so the selection and the undo history never cross files.
    var editor by remember { mutableStateOf(TextFieldState()) }
    var saved by remember { mutableStateOf("") }
    var loadingFile by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var fileError by remember { mutableStateOf<String?>(null) }
    var validation by remember { mutableStateOf<String?>(null) }
    var showDiscard by remember { mutableStateOf(false) }
    var pendingAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    var nameRequest by remember { mutableStateOf<NameRequest?>(null) }
    var deletePath by remember { mutableStateOf<String?>(null) }

    val dirty by remember {
        derivedStateOf { selected != null && !loadingFile && !editor.text.contentEquals(saved) }
    }
    val canSave = selected != null && !loadingFile && !saving && dirty
    val selectedEntry = remember(tree, selected) {
        selected?.let { path -> findNode(tree, path)?.entry }
    }
    val flatNodes = remember(tree, expanded) { flatten(tree, expanded) }
    val vertical = rememberScrollState()

    suspend fun loadTreeNow() {
        treeLoading = true
        try {
            val nodes = withContext(Dispatchers.IO) { buildTree(store) }
            tree = nodes
            expanded = allDirectories(nodes)
            treeError = null
            val current = selected
            if (current != null && findNode(nodes, current) == null) selected = null
        } catch (failure: Exception) {
            treeError = failure.describe()
        } finally {
            treeLoading = false
        }
    }

    fun refreshTree() {
        scope.launch { loadTreeNow() }
    }

    fun showDiscardOr(action: () -> Unit) {
        if (dirty) {
            pendingAction = action
            showDiscard = true
        } else {
            action()
        }
    }

    fun select(path: String) {
        if (path == selected) return
        showDiscardOr { selected = path }
    }

    fun requestBack() {
        showDiscardOr(onBack)
    }

    fun save() {
        val path = selected ?: return
        val content = editor.text.toString()
        scope.launch {
            saving = true
            try {
                withContext(Dispatchers.IO) { store.writeText(path, content) }
                saved = content
                fileError = null
                validation = if (path == MihomoConfigStore.PROFILE) {
                    try {
                        withContext(Dispatchers.IO) {
                            MihomoCore.validate(store.root.absolutePath, content)
                        }
                    } catch (failure: RuntimeException) {
                        failure.describe()
                    } catch (failure: LinkageError) {
                        failure.describe()
                    }
                } else {
                    null
                }
            } catch (failure: Exception) {
                fileError = failure.describe()
            } finally {
                saving = false
            }
        }
    }

    fun runFileOperation(block: () -> Unit) {
        scope.launch {
            try {
                withContext(Dispatchers.IO) { block() }
                fileError = null
                loadTreeNow()
            } catch (failure: Exception) {
                fileError = failure.describe()
            }
        }
    }

    LaunchedEffect(store) {
        try {
            withContext(Dispatchers.IO) { store.ensureProfile() }
            loadTreeNow()
        } catch (failure: Exception) {
            treeError = failure.describe()
            treeLoading = false
        }
    }

    // mihomo and the file operations change the directory; coming back to the editor re-reads it.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshTree()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(selected) {
        val path = selected
        if (path == null) {
            editor = TextFieldState()
            saved = ""
            validation = null
            fileError = null
            return@LaunchedEffect
        }
        loadingFile = true
        try {
            val content = withContext(Dispatchers.IO) { store.readText(path) }
            editor = TextFieldState(content, TextRange.Zero)
            saved = content
            validation = null
            fileError = null
            vertical.scrollTo(0)
        } catch (failure: Exception) {
            editor = TextFieldState()
            saved = ""
            validation = null
            fileError = failure.describe()
        } finally {
            loadingFile = false
        }
    }

    LaunchedEffect(editor) {
        snapshotFlow { editor.text.toString() }.drop(1).collect {
            validation = null
            fileError = null
        }
    }

    BackHandler { requestBack() }

    Column(modifier = modifier.fillMaxSize()) {
        PageTopBar(title = R.string.config_title, onBack = { requestBack() }) {
            TextButton(onClick = { save() }, enabled = canSave) {
                Text(
                    stringResource(
                        if (saving) R.string.config_saving else R.string.config_save,
                    ),
                )
            }
        }
        Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .weight(0.4f)
                    .fillMaxHeight()
                    .padding(start = 12.dp, bottom = 12.dp)
                    .clip(MaterialTheme.shapes.large)
                    .background(MaterialTheme.colorScheme.surfaceContainer),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(
                        onClick = {
                            val base = baseDirectory(selectedEntry)
                            nameRequest = NameRequest(
                                title = R.string.config_new_file,
                                initial = "",
                                confirm = R.string.config_create,
                            ) { name ->
                                nameRequest = null
                                runFileOperation { store.createFile(pathOf(base, name)) }
                            }
                        },
                        modifier = Modifier.size(40.dp),
                    ) {
                        Icon(
                            imageVector = TekitIcons.FileAdd,
                            contentDescription = stringResource(R.string.config_new_file),
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    IconButton(
                        onClick = {
                            val base = baseDirectory(selectedEntry)
                            nameRequest = NameRequest(
                                title = R.string.config_new_folder,
                                initial = "",
                                confirm = R.string.config_create,
                            ) { name ->
                                nameRequest = null
                                runFileOperation { store.createDirectory(pathOf(base, name)) }
                            }
                        },
                        modifier = Modifier.size(40.dp),
                    ) {
                        Icon(
                            imageVector = TekitIcons.FolderAdd,
                            contentDescription = stringResource(R.string.config_new_folder),
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
                treeError?.let { message ->
                    SelectionContainer {
                        Text(
                            text = stringResource(R.string.config_load_failed, message),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                        )
                    }
                }
                if (treeLoading) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                        Text(stringResource(R.string.config_loading), style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (!treeLoading && treeError == null && flatNodes.isEmpty()) {
                    Text(
                        text = stringResource(R.string.config_empty),
                        modifier = Modifier.padding(12.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                LazyColumn(Modifier.fillMaxSize()) {
                    items(flatNodes, key = { it.first.entry.path }) { (node, depth) ->
                        ConfigTreeRow(
                            node = node,
                            depth = depth,
                            expanded = node.entry.path in expanded,
                            selected = node.entry.path == selected,
                            onClick = {
                                if (node.entry.directory) {
                                    expanded = if (node.entry.path in expanded) {
                                        expanded - node.entry.path
                                    } else {
                                        expanded + node.entry.path
                                    }
                                } else {
                                    select(node.entry.path)
                                }
                            },
                        )
                    }
                }
            }
            Column(Modifier.weight(0.6f).fillMaxHeight()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 4.dp, top = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = selected ?: stringResource(R.string.config_no_file),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (dirty) {
                            Text(
                                text = stringResource(R.string.config_dirty),
                                color = MaterialTheme.colorScheme.primary,
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                    }
                    IconButton(
                        onClick = {
                            val entry = selectedEntry ?: return@IconButton
                            nameRequest = NameRequest(
                                title = R.string.config_rename,
                                initial = entry.name,
                                confirm = R.string.config_rename,
                            ) { name ->
                                nameRequest = null
                                val old = selected
                                if (old != null) {
                                    scope.launch {
                                        try {
                                            val newPath = withContext(Dispatchers.IO) {
                                                store.rename(old, name)
                                            }
                                            selected = newPath
                                            fileError = null
                                            loadTreeNow()
                                        } catch (failure: Exception) {
                                            fileError = failure.describe()
                                        }
                                    }
                                }
                            }
                        },
                        enabled = selectedEntry != null && !dirty && !saving,
                        modifier = Modifier.size(40.dp),
                    ) {
                        Icon(
                            imageVector = TekitIcons.Edit,
                            contentDescription = stringResource(R.string.config_rename),
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    IconButton(
                        onClick = { deletePath = selected },
                        enabled = selected != null && !saving,
                        modifier = Modifier.size(40.dp),
                    ) {
                        Icon(
                            imageVector = TekitIcons.Delete,
                            contentDescription = stringResource(R.string.config_delete),
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
                fileError?.let { message ->
                    SelectionContainer {
                        Text(
                            text = stringResource(R.string.config_file_error, message),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
                        )
                    }
                }
                validation?.let { message ->
                    SelectionContainer {
                        Text(
                            text = stringResource(R.string.config_validation_failed, message),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 12.dp)
                        .clip(MaterialTheme.shapes.large)
                        .background(MaterialTheme.colorScheme.surfaceContainerLow)
                        .padding(horizontal = 12.dp),
                ) {
                    when {
                        selected == null -> Text(
                            text = stringResource(R.string.config_pick_file),
                            modifier = Modifier.padding(vertical = 12.dp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall,
                        )
                        loadingFile -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                        // The field owns its scrolling: it follows a dragged selection handle only
                        // through its own scroll state. Long lines wrap, so selecting one never
                        // pans sideways.
                        else -> BasicTextField(
                            state = editor,
                            scrollState = vertical,
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(vertical = 12.dp),
                            textStyle = TextStyle(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 14.sp,
                                lineHeight = 21.sp,
                                color = MaterialTheme.colorScheme.onSurface,
                            ),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            readOnly = saving,
                        )
                    }
                }
            }
        }
    }

    nameRequest?.let { request ->
        NameDialog(
            request = request,
            onDismiss = { nameRequest = null },
        )
    }
    deletePath?.let { path ->
        AlertDialog(
            onDismissRequest = { deletePath = null },
            title = { Text(stringResource(R.string.config_delete_title)) },
            text = { Text(stringResource(R.string.config_delete_message, path)) },
            confirmButton = {
                TextButton(onClick = {
                    deletePath = null
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) { store.delete(path) }
                            if (selected == path) selected = null
                            fileError = null
                            loadTreeNow()
                        } catch (failure: Exception) {
                            fileError = failure.describe()
                        }
                    }
                }) {
                    Text(stringResource(R.string.config_delete_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { deletePath = null }) {
                    Text(stringResource(R.string.config_cancel))
                }
            },
        )
    }
    if (showDiscard) {
        AlertDialog(
            onDismissRequest = { showDiscard = false },
            title = { Text(stringResource(R.string.config_discard_title)) },
            text = { Text(stringResource(R.string.config_discard_message)) },
            confirmButton = {
                TextButton(onClick = {
                    showDiscard = false
                    val action = pendingAction
                    pendingAction = null
                    action?.invoke()
                }) {
                    Text(stringResource(R.string.config_discard))
                }
            },
            dismissButton = {
                TextButton(onClick = { showDiscard = false }) {
                    Text(stringResource(R.string.config_keep_editing))
                }
            },
        )
    }
}

@Composable
private fun ConfigTreeRow(
    node: ConfigNode,
    depth: Int,
    expanded: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val entry = node.entry
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 6.dp)
            .clip(MaterialTheme.shapes.medium)
            .background(if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Spacer(Modifier.width((depth * 12).dp))
        if (entry.directory) {
            Icon(
                imageVector = if (expanded) {
                    TekitIcons.ChevronDown
                } else {
                    TekitIcons.ChevronRight
                },
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Spacer(Modifier.width(16.dp))
        }
        Icon(
            imageVector = if (entry.directory) {
                TekitIcons.Folder
            } else {
                TekitIcons.Document
            },
            contentDescription = null,
            modifier = Modifier
                .padding(end = Spacing.XSmall)
                .size(Spacing.IconSmall),
            tint = MaterialTheme.colorScheme.primary,
        )
        Text(
            text = entry.name,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
private fun NameDialog(request: NameRequest, onDismiss: () -> Unit) {
    var value by remember(request) { mutableStateOf(request.initial) }
    var invalid by remember(request) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(request.title)) },
        text = {
            Column {
                OutlinedTextField(
                    value = value,
                    onValueChange = {
                        value = it
                        invalid = false
                    },
                    singleLine = true,
                    placeholder = { Text(stringResource(R.string.config_name_hint)) },
                    isError = invalid,
                )
                if (invalid) {
                    Text(
                        text = stringResource(R.string.config_name_invalid),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val name = value.trim()
                if (!validName(name)) {
                    invalid = true
                } else {
                    request.onConfirm(name)
                }
            }) {
                Text(stringResource(request.confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.config_cancel))
            }
        },
    )
}

private fun validName(name: String): Boolean =
    name.isNotEmpty() && name != "." && name != ".." && '/' !in name && '\\' !in name

private fun baseDirectory(entry: ConfigEntry?): String = when {
    entry == null -> ""
    entry.directory -> entry.path
    else -> parentDirectory(entry.path)
}

private fun parentDirectory(path: String): String = path.substringBeforeLast('/', "")

private fun pathOf(base: String, name: String): String = if (base.isEmpty()) name else "$base/$name"

private fun buildTree(store: MihomoConfigStore): List<ConfigNode> {
    fun children(path: String, depth: Int): List<ConfigNode> {
        if (depth > 32) return emptyList()
        return store.list(path)
            .filter { it.directory || it.name.isNotEmpty() }
            .map { entry ->
                ConfigNode(
                    entry = entry,
                    children = if (entry.directory) children(entry.path, depth + 1) else emptyList(),
                )
            }
    }
    return children("", 0)
}

private fun allDirectories(nodes: List<ConfigNode>): Set<String> {
    val result = linkedSetOf<String>()
    fun visit(node: ConfigNode) {
        if (node.entry.directory) {
            result += node.entry.path
            node.children.forEach(::visit)
        }
    }
    nodes.forEach(::visit)
    return result
}

private fun findNode(nodes: List<ConfigNode>, path: String): ConfigNode? {
    for (node in nodes) {
        if (node.entry.path == path) return node
        findNode(node.children, path)?.let { return it }
    }
    return null
}

private fun flatten(
    nodes: List<ConfigNode>,
    expanded: Set<String>,
    depth: Int = 0,
): List<Pair<ConfigNode, Int>> = buildList {
    for (node in nodes) {
        add(node to depth)
        if (node.entry.directory && node.entry.path in expanded) {
            addAll(flatten(node.children, expanded, depth + 1))
        }
    }
}
