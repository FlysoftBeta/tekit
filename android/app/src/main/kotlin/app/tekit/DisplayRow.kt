package app.tekit

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.tekit.ui.ActionFeedback
import kotlin.math.roundToInt

/**
 * The smallest-width row: title and value on one line, the slider below. The system holds the
 * current value, the App only the baseline; without a baseline there is nothing to show yet.
 */
@Composable
internal fun DisplayRow() {
    val display: DisplayViewModel = viewModel()
    val state by display.state.collectAsStateWithLifecycle()
    val appState by ProductRuntime.state.collectAsStateWithLifecycle()
    val configuration = LocalConfiguration.current
    val density = configuration.densityDpi
    val baseline = appState?.displayBaseDensity ?: return
    val current = DisplayScale.percent(baseline, density)
    // Any state change (undone, failed) puts the thumb back to the actual value.
    var position by remember(current, state.changing, state.secondsLeft == null) {
        mutableFloatStateOf(current.toFloat())
    }
    // A current value between two steps stays as it is until the slider is moved.
    fun percentAt(value: Float) = if (value == current.toFloat()) current else DisplayScale.snap(value)
    val selected = percentAt(position)
    val width = configuration.smallestScreenWidthDp * density.toFloat() / DisplayScale.density(baseline, selected)
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(R.string.display_title),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodyLarge,
            )
            Text(
                text = stringResource(R.string.display_value, selected, width.roundToInt()),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        Slider(
            value = position,
            onValueChange = { position = it },
            onValueChangeFinished = {
                // Read here: a tap moves and finishes before recomposition.
                val target = DisplayScale.density(baseline, percentAt(position))
                if (target != density) display.attempt(target)
            },
            valueRange = DisplayScale.MIN_PERCENT.toFloat()..DisplayScale.MAX_PERCENT.toFloat(),
            steps = (DisplayScale.MAX_PERCENT - DisplayScale.MIN_PERCENT) / DisplayScale.STEP_PERCENT - 1,
            enabled = !state.changing && state.secondsLeft == null,
        )
        ActionFeedback(state.action)
    }
}

/** Shown while a density is on trial; anything but the button undoes it. */
@Composable
internal fun DisplayTrialDialog() {
    val display: DisplayViewModel = viewModel()
    val state by display.state.collectAsStateWithLifecycle()
    val seconds = state.secondsLeft ?: return
    AlertDialog(
        onDismissRequest = display::cancel,
        title = { Text(stringResource(R.string.display_confirm_title)) },
        text = { Text(stringResource(R.string.display_confirm_text, seconds)) },
        confirmButton = {
            TextButton(onClick = display::confirm) { Text(stringResource(R.string.display_confirm)) }
        },
    )
}
