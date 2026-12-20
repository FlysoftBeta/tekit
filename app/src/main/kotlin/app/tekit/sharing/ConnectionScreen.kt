package app.tekit.sharing

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import app.tekit.R
import app.tekit.ui.LinkItem
import app.tekit.ui.PageContent
import app.tekit.ui.PageTopBar
import app.tekit.ui.TekitTheme

internal fun ComponentActivity.setConnectionContent(content: @Composable () -> Unit) {
    enableEdgeToEdge()
    setContent {
        TekitTheme {
            Scaffold(topBar = {
                PageTopBar(title = R.string.status_sharing_title, onBack = ::finish)
            }) { insets ->
                Box(Modifier.padding(insets)) {
                    PageContent { content() }
                }
            }
        }
    }
}

@Composable
internal fun ConnectionDisconnectAction(enabled: Boolean, onClick: () -> Unit) {
    LinkItem(
        title = stringResource(R.string.status_sharing_revoke),
        enabled = enabled,
        destructive = true,
        onClick = onClick,
    )
}
