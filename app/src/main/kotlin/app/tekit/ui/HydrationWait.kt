package app.tekit.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.tekit.ProductRuntime
import app.tekit.R
import app.tekit.protocol.HydrationState

/**
 * The only screen of a dehydrated App: it reports the read-only hydration observation and offers
 * no normal navigation, settings or manual hydrate action.
 */
@Composable
internal fun HydrationWaitScreen(
    snapshot: ProductRuntime.Snapshot,
    onRefresh: () -> Unit,
) {
    val loaded = snapshot.stateLoaded
    val hydration = snapshot.hydration
    val title = stringResource(
        if (loaded) R.string.hydration_wait_title else R.string.hydration_wait_loading,
    )
    val message = when {
        !loaded -> stringResource(R.string.hydration_wait_reading)
        hydration == null -> stringResource(R.string.hydration_wait_daemon)
        hydration.state == HydrationState.HYDRATING ->
            stringResource(R.string.hydration_wait_hydrating)
        hydration.state == HydrationState.DEHYDRATING ->
            stringResource(R.string.hydration_wait_dehydrating)
        hydration.state == HydrationState.DEHYDRATED ->
            stringResource(R.string.hydration_wait_dehydrated)
        else -> stringResource(R.string.hydration_wait_hydrated)
    }
    val active = !loaded ||
        hydration?.state == HydrationState.DEHYDRATING ||
        hydration?.state == HydrationState.HYDRATING
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .padding(Spacing.Large),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Spacing.Medium),
        ) {
            Icon(
                imageVector = TekitIcons.Daemon,
                contentDescription = null,
                modifier = Modifier.size(48.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                textAlign = TextAlign.Center,
            )
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            if (active) {
                CircularProgressIndicator()
            }
            snapshot.hydrationError?.let { error ->
                Text(
                    text = error,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    textAlign = TextAlign.Center,
                )
            }
            TextButton(onClick = onRefresh) {
                Text(stringResource(R.string.hydration_wait_refresh))
            }
        }
    }
}
