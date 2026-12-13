package app.tekit

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tekit.dock.DockCard
import app.tekit.dock.DockController
import app.tekit.dock.launchPackage
import app.tekit.ui.DockActions
import app.tekit.ui.DockScreen
import app.tekit.ui.LauncherApp
import app.tekit.ui.TekitTheme

/**
 * The assistant entry. Long-press Home launches this activity because tekit-daemon registered it as
 * the system assistant; it is tekit's visible entry point and shows the dock over whatever app is
 * in front.
 */
class AssistantActivity : ComponentActivity() {
    private val actions = object : DockActions {
        override fun open(card: DockCard) = DockController.open(card) { leave() }
        override fun close(card: DockCard) = DockController.close(card)
        override fun forget(card: DockCard) = DockController.forgetCard(card)
        override fun closeAll() = DockController.closeAll()
        override fun launch(app: LauncherApp) {
            DockController.launchedFromDrawer(app.packageName)
            launchPackage(app.packageName)
            leave()
        }
        override fun setPinned(app: LauncherApp, pinned: Boolean) = DockController.setPinned(app.packageName, pinned)
        override fun reorderPinned(order: List<String>) = DockController.reorderPinned(order)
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

    /**
     * A second ASSIST reaches the singleTop activity instead of creating a window; the board of the
     * previous opening must not be shown while the new one loads.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        DockController.beginOpening()
        DockController.refresh()
    }

    /** The dock animates itself; the window leaves without the default activity transition. */
    @Suppress("DEPRECATION")
    private fun leave() {
        finish()
        overridePendingTransition(0, 0)
    }
}
