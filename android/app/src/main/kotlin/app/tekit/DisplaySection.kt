package app.tekit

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
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.tekit.ui.ActionFeedback
import app.tekit.ui.SectionCard
import kotlin.math.roundToInt

/** The smallest-width slider; the system holds the current value, the App only the baseline. */
@Composable
internal fun DisplaySection(daemonConnected: Boolean) {
    val display: DisplayViewModel = viewModel()
    val state by display.state.collectAsStateWithLifecycle()
    val appState by ProductRuntime.state.collectAsStateWithLifecycle()
    val configuration = LocalConfiguration.current
    val density = configuration.densityDpi
    SectionCard(stringResource(R.string.settings_display_title)) {
        Text(
            text = stringResource(R.string.settings_display_hint),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
        val baseline = appState?.displayBaseDensity
        if (baseline == null) {
            Text(
                text = stringResource(R.string.settings_display_unmeasured),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        } else {
            val current = DisplayScale.percent(baseline, density)
            // Any state change (undone, failed) puts the thumb back to the actual value.
            var position by remember(current, state.changing, state.secondsLeft == null) {
                mutableFloatStateOf(current.toFloat())
            }
            // A current value between two steps stays as it is until the slider is moved.
            fun percentAt(value: Float) = if (value == current.toFloat()) current else DisplayScale.snap(value)
            val selected = percentAt(position)
            val width = configuration.smallestScreenWidthDp * density.toFloat() / DisplayScale.density(baseline, selected)
            Text(
                text = stringResource(R.string.settings_display_value, selected, width.roundToInt()),
                style = MaterialTheme.typography.bodyMedium,
            )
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
                enabled = daemonConnected && !state.changing && state.secondsLeft == null,
            )
            if (!daemonConnected) {
                Text(
                    text = stringResource(R.string.settings_display_daemon_required),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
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
        title = { Text(stringResource(R.string.settings_display_confirm_title)) },
        text = { Text(stringResource(R.string.settings_display_confirm_text, seconds)) },
        confirmButton = {
            TextButton(onClick = display::confirm) { Text(stringResource(R.string.settings_display_confirm)) }
        },
    )
}
