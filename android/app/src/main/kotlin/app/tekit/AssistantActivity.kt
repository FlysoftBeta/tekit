package app.tekit

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tekit.ui.TekitTheme

/**
 * The assistant entry. Long-press Home launches this activity because teksystemd registered it as
 * the system assistant; it is tekit's only visible entry point and shows the dock over whatever
 * app is in front.
 */
class AssistantActivity : ComponentActivity() {
    private val actions = object : DockActions {
        override fun open(card: DockCard) = DockController.open(card) { leave() }
        override fun close(card: DockCard) = DockController.close(card)
        override fun forget(card: DockCard) = DockController.forgetCard(card)
        override fun appInfo(packageName: String) {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
            startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            leave()
        }
        override fun closeAll() = DockController.closeAll()
        override fun launch(app: LauncherApp) {
            DockController.launchedFromDrawer(app.packageName)
            launchPackage(app.packageName)
            leave()
        }
        override fun setPinned(app: LauncherApp, pinned: Boolean) = DockController.setPinned(app.packageName, pinned)
        override fun dismiss() = leave()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        DockController.beginOpening()
        setContent {
            TekitTheme {
                val state by DockController.state.collectAsStateWithLifecycle()
                DockScreen(state, actions)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        DockController.refresh()
    }

    /** The dock animates itself; the window leaves without the default activity transition. */
    @Suppress("DEPRECATION")
    private fun leave() {
        finish()
        overridePendingTransition(0, 0)
    }
}
