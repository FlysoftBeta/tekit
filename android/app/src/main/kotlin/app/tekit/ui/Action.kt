package app.tekit.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import app.tekit.state.ActionState
import app.tekit.R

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
            text = if (state.error.code.mayHaveExecuted) {
                stringResource(R.string.action_may_have_executed, state.error.message)
            } else {
                state.error.message
            },
            modifier = modifier,
            color = colors.error,
            style = typography.bodyMedium,
        )
    }
}
