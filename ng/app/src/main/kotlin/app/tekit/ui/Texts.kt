package app.tekit.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/** Secondary explanation under a section title. */
@Composable
internal fun Hint(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        modifier = modifier,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall,
    )
}

/** The same hint with the page gutter, for use directly inside a [SettingsPage]. */
@Composable
internal fun PageHint(text: String) {
    Hint(text, Modifier.padding(horizontal = Spacing.XSmall))
}
