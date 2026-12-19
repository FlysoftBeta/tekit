package app.tekit

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import app.tekit.ui.HeroCard
import app.tekit.ui.HeroTone
import app.tekit.ui.PageContent
import app.tekit.ui.PageTopBar
import app.tekit.ui.TekitIcons
import app.tekit.ui.TekitTheme

/** The read-only product status for an installation missing Android management authority. */
class ManagementStatusActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val companion = intent.getBooleanExtra(EXTRA_COMPANION, false)
        setContent {
            TekitTheme {
                Scaffold(topBar = { PageTopBar(title = R.string.status_title) }) { insets ->
                    Box(Modifier.padding(insets)) {
                        PageContent {
                            HeroCard(
                                icon = if (companion) TekitIcons.Vpn else TekitIcons.Daemon,
                                title = stringResource(
                                    if (companion) R.string.management_companion_authority_title
                                    else R.string.management_reinstall_title,
                                ),
                                summary = stringResource(
                                    if (companion) R.string.management_companion_authority_message
                                    else R.string.management_reinstall_primary,
                                ),
                                tone = HeroTone.Problem,
                            )
                        }
                    }
                }
            }
        }
    }

    internal companion object {
        private const val EXTRA_COMPANION = "companion"

        fun open(activity: Activity, companion: Boolean) {
            activity.startActivity(
                Intent(activity, ManagementStatusActivity::class.java)
                    .putExtra(EXTRA_COMPANION, companion)
                    .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
            )
        }
    }
}
