package app.tekit

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.tekit.ui.ActionFeedback
import app.tekit.ui.DetailTopBar

@Composable
internal fun MihomoScreen(onBack: () -> Unit) {
    val viewModel: MihomoViewModel = viewModel()
    val ui by viewModel.state.collectAsStateWithLifecycle()
    val document = ui.document
    val action = ui.action
    val saving = document != null && action == ActionState.Running
    var confirmDiscard by rememberSaveable { mutableStateOf(false) }
    val requestBack = {
        if (!saving) {
            if (document?.hasChanges == true) {
                confirmDiscard = true
            } else {
                onBack()
            }
        }
    }
    BackHandler(onBack = requestBack)
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(action) {
        if (action is ActionState.Succeeded) {
            snackbar.showSnackbar(action.text)
            viewModel.acknowledgeSave()
        }
    }
    Scaffold(
        modifier = Modifier.imePadding(),
        topBar = {
            DetailTopBar(R.string.mihomo_title, requestBack) {
                TextButton(onClick = viewModel::save, enabled = document != null && !saving) {
                    Text(stringResource(R.string.mihomo_save))
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(Modifier.padding(padding).consumeWindowInsets(padding).fillMaxSize()) {
            if (action is ActionState.Failed) {
                ProfileError(action.error.message)
            }
            if (document != null) {
                ProfileTextField(document.draft, saving, viewModel::edit)
            } else if (action !is ActionState.Failed) {
                ActionFeedback(action, Modifier.padding(16.dp))
            }
        }
    }
    if (confirmDiscard) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = false },
            title = { Text(stringResource(R.string.mihomo_unsaved)) },
            confirmButton = {
                TextButton(onClick = onBack) {
                    Text(stringResource(R.string.mihomo_discard))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDiscard = false }) {
                    Text(stringResource(R.string.mihomo_keep_editing))
                }
            },
        )
    }
}

@Composable
private fun ProfileTextField(text: String, readOnly: Boolean, onEdit: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val label = stringResource(R.string.mihomo_editor_label)
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val viewportWidth = maxWidth
        BasicTextField(
            value = text,
            onValueChange = onEdit,
            modifier = Modifier
                .fillMaxHeight()
                .horizontalScroll(rememberScrollState())
                .widthIn(min = viewportWidth)
                .padding(16.dp)
                .semantics { contentDescription = label },
            readOnly = readOnly,
            textStyle = MaterialTheme.typography.bodyMedium.copy(
                color = colors.onSurface,
                fontFamily = FontFamily.Monospace,
                fontSize = 13.sp,
            ),
            cursorBrush = SolidColor(colors.primary),
        )
    }
}

@Composable
private fun ProfileError(message: String) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = colors.errorContainer,
        contentColor = colors.onErrorContainer,
    ) {
        Text(
            text = message,
            modifier = Modifier.heightIn(max = 160.dp).verticalScroll(rememberScrollState()).padding(16.dp),
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}
