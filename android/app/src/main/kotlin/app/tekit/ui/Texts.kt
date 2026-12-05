package app.tekit.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import app.tekit.R

/** Secondary explanation under a section title. */
@Composable
internal fun Hint(text: String) {
    Text(
        text = text,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall,
    )
}

/** Shown next to a control that stays disabled until teksystemd is attached. */
@Composable
internal fun DaemonRequired() {
    Text(
        text = stringResource(R.string.daemon_required),
        color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodySmall,
    )
}
