package app.tekit

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tekit.ui.TekitTheme

/**
 * The assistant entry. Long-press Home launches this activity because teksystemd registered it as
 * the system assistant; it is tekit's only visible entry point and shows the dock over whatever
 * app is in front.
 */
class AssistantActivity : ComponentActivity() {
    private val dock: DockViewModel by viewModels()

    private val actions = object : DockActions {
        override fun open(card: DockCard) = dock.open(card) { leave() }
        override fun remove(card: DockCard) = dock.remove(card)
        override fun clearAll() = dock.clearAll()
        override fun launch(app: LauncherApp) {
            this@AssistantActivity.launch(app)
            leave()
        }
        override fun dismiss() = leave()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            TekitTheme {
                val state by dock.state.collectAsStateWithLifecycle()
                DockScreen(state, actions)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        dock.refresh()
    }

    /** The dock animates itself; the window leaves without the default activity transition. */
    @Suppress("DEPRECATION")
    private fun leave() {
        finish()
        overridePendingTransition(0, 0)
    }
}
