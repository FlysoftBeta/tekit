package app.tekit.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.tekit.R
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSession.PromptDelegate.AlertPrompt
import org.mozilla.geckoview.GeckoSession.PromptDelegate.BasePrompt
import org.mozilla.geckoview.GeckoSession.PromptDelegate.ButtonPrompt
import org.mozilla.geckoview.GeckoSession.PromptDelegate.ChoicePrompt
import org.mozilla.geckoview.GeckoSession.PromptDelegate.PromptInstanceDelegate
import org.mozilla.geckoview.GeckoSession.PromptDelegate.PromptResponse
import org.mozilla.geckoview.GeckoSession.PromptDelegate.TextPrompt

/** A page prompt waiting for the user, with the result GeckoView is waiting on. */
internal class PendingPrompt(val prompt: BasePrompt, private val result: GeckoResult<PromptResponse>) {
    private var answered = false

    /** Building [response] already marks the prompt complete, so only this flag tells a second answer apart. */
    fun answer(response: PromptResponse) {
        if (answered) return
        answered = true
        result.complete(response)
    }

    fun dismiss() = answer(prompt.dismiss())
}

/**
 * GeckoView draws no prompts of its own: `<select>` menus, `alert`, `confirm` and `prompt` reach the
 * App through this delegate. [shown] holds the prompt on screen until it is answered or the page
 * withdraws it.
 */
internal class WebPromptDelegate(private val shown: MutableState<PendingPrompt?>) : GeckoSession.PromptDelegate {
    override fun onChoicePrompt(session: GeckoSession, prompt: ChoicePrompt) = pending(prompt)

    override fun onAlertPrompt(session: GeckoSession, prompt: AlertPrompt) = pending(prompt)

    override fun onButtonPrompt(session: GeckoSession, prompt: ButtonPrompt) = pending(prompt)

    override fun onTextPrompt(session: GeckoSession, prompt: TextPrompt) = pending(prompt)

    private fun pending(prompt: BasePrompt): GeckoResult<PromptResponse> {
        val result = GeckoResult<PromptResponse>()
        val pending = PendingPrompt(prompt, result)
        val close = { if (shown.value === pending) shown.value = null }
        prompt.delegate = object : PromptInstanceDelegate {
            override fun onPromptDismiss(prompt: BasePrompt) = close()
        }
        result.accept { close() }
        shown.value = pending
        return result
    }
}

@Composable
internal fun WebPromptDialog(pending: PendingPrompt) {
    when (val prompt = pending.prompt) {
        is ChoicePrompt -> ChoiceDialog(prompt, pending)
        is AlertPrompt -> AlertDialog(
            onDismissRequest = pending::dismiss,
            title = prompt.title?.takeIf { it.isNotBlank() }?.let { { Text(it) } },
            text = { Text(prompt.message.orEmpty()) },
            confirmButton = {
                TextButton(onClick = pending::dismiss) { Text(stringResource(R.string.dialog_ok)) }
            },
        )
        is ButtonPrompt -> AlertDialog(
            onDismissRequest = pending::dismiss,
            title = prompt.title?.takeIf { it.isNotBlank() }?.let { { Text(it) } },
            text = { Text(prompt.message.orEmpty()) },
            confirmButton = {
                TextButton(onClick = { pending.answer(prompt.confirm(ButtonPrompt.Type.POSITIVE)) }) {
                    Text(stringResource(R.string.dialog_ok))
                }
            },
            dismissButton = {
                TextButton(onClick = { pending.answer(prompt.confirm(ButtonPrompt.Type.NEGATIVE)) }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
        is TextPrompt -> TextDialog(prompt, pending)
        else -> LaunchedEffect(pending) { pending.dismiss() }
    }
}

@Composable
private fun TextDialog(prompt: TextPrompt, pending: PendingPrompt) {
    var value by remember(prompt) { mutableStateOf(prompt.defaultValue.orEmpty()) }
    AlertDialog(
        onDismissRequest = pending::dismiss,
        title = prompt.title?.takeIf { it.isNotBlank() }?.let { { Text(it) } },
        text = {
            Column {
                prompt.message?.takeIf { it.isNotBlank() }?.let { Text(it, Modifier.padding(bottom = 12.dp)) }
                OutlinedTextField(value = value, onValueChange = { value = it }, singleLine = true)
            }
        },
        confirmButton = {
            TextButton(onClick = { pending.answer(prompt.confirm(value)) }) { Text(stringResource(R.string.dialog_ok)) }
        },
        dismissButton = {
            TextButton(onClick = pending::dismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

/** A `<select>`: one tap picks a single option; a multiple select confirms its checked set. */
@Composable
private fun ChoiceDialog(prompt: ChoicePrompt, pending: PendingPrompt) {
    val multiple = prompt.type == ChoicePrompt.Type.MULTIPLE
    val rows = remember(prompt) { flatten(prompt.choices.orEmpty().toList(), depth = 0) }
    var checked by remember(prompt) {
        mutableStateOf(rows.mapNotNull { row -> row.choice.takeIf { it.selected && it.items == null }?.id }.toSet())
    }
    AlertDialog(
        onDismissRequest = pending::dismiss,
        title = prompt.title?.takeIf { it.isNotBlank() }?.let { { Text(it) } },
        text = {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 480.dp)) {
                items(rows) { row ->
                    val choice = row.choice
                    when {
                        choice.separator -> HorizontalDivider(Modifier.padding(vertical = 4.dp))
                        choice.items != null -> Text(
                            text = choice.label,
                            modifier = Modifier.padding(start = (row.depth * 16).dp, top = 12.dp, bottom = 4.dp),
                            color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.labelLarge,
                        )
                        else -> ChoiceRow(
                            choice = choice,
                            depth = row.depth,
                            multiple = multiple,
                            selected = if (multiple) choice.id in checked else choice.selected,
                            onClick = {
                                if (multiple) {
                                    checked = if (choice.id in checked) checked - choice.id else checked + choice.id
                                } else {
                                    pending.answer(prompt.confirm(choice))
                                }
                            },
                        )
                    }
                }
            }
        },
        confirmButton = {
            if (multiple) {
                TextButton(
                    onClick = {
                        val picked = rows.map { it.choice }.filter { it.id in checked }.toTypedArray()
                        pending.answer(prompt.confirm(picked))
                    },
                ) {
                    Text(stringResource(R.string.dialog_ok))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = pending::dismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

@Composable
private fun ChoiceRow(
    choice: ChoicePrompt.Choice,
    depth: Int,
    multiple: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = !choice.disabled, onClick = onClick)
            .padding(start = (depth * 16).dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (multiple) {
            Checkbox(checked = selected, onCheckedChange = null, enabled = !choice.disabled)
        } else {
            RadioButton(selected = selected, onClick = null, enabled = !choice.disabled)
        }
        Text(
            text = choice.label,
            modifier = Modifier.padding(start = 12.dp),
            color = if (choice.disabled) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
        )
    }
}

private class ChoiceLine(val choice: ChoicePrompt.Choice, val depth: Int)

/** `<optgroup>`s arrive as choices with child items; they become a header followed by its options. */
private fun flatten(choices: List<ChoicePrompt.Choice>, depth: Int): List<ChoiceLine> = choices.flatMap { choice ->
    val children = choice.items
    if (children == null) {
        listOf(ChoiceLine(choice, depth))
    } else {
        listOf(ChoiceLine(choice, depth)) + flatten(children.toList(), depth + 1)
    }
}
