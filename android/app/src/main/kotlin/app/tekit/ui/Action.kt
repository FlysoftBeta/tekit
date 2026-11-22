package app.tekit.ui

import androidx.annotation.StringRes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import app.tekit.ActionState
import app.tekit.R
import app.tekit.protocol.ErrorCode

@Composable
internal fun ActionFeedback(state: ActionState, modifier: Modifier = Modifier) {
    val typography = MaterialTheme.typography
    val colors = MaterialTheme.colorScheme
    when (state) {
        ActionState.Idle -> Unit
        ActionState.Running -> Text(
            text = stringResource(R.string.action_running),
            modifier = modifier,
            color = colors.onSurfaceVariant,
            style = typography.bodyMedium,
        )
        is ActionState.Succeeded -> Text(
            text = state.text,
            modifier = modifier,
            style = typography.bodyMedium,
        )
        is ActionState.Failed -> Text(
            text = stringResource(
                R.string.action_error,
                state.error.code.name,
                stringResource(state.error.code.executionLabelRes()),
                state.error.message,
            ),
            modifier = modifier,
            color = colors.error,
            style = typography.bodyMedium,
        )
    }
}

@StringRes
internal fun ErrorCode.executionLabelRes(): Int =
    if (mayHaveExecuted) R.string.action_may_have_executed else R.string.action_not_executed
