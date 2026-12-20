package app.tekit.dock

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.tekit.ui.DockActions
import app.tekit.ui.DockScreen
import app.tekit.ui.LauncherApp
import app.tekit.ui.TekitTheme

/** Hosts Dock with instrumentation-supplied state. */
class DockFixtureActivity : ComponentActivity() {
    private var state by mutableStateOf<DockUiState?>(null)

    private val actions = object : DockActions {
        override fun open(card: DockCard) = Unit
        override fun close(card: DockCard) = Unit
        override fun forget(card: DockCard) = Unit
        override fun closeAll() = Unit
        override fun launch(app: LauncherApp) = Unit
        override fun setPinned(app: LauncherApp, pinned: Boolean) = Unit
        override fun reorderPinned(order: List<String>) = Unit
        override fun dismiss() = finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            TekitTheme {
                state?.let { DockScreen(it, actions) }
            }
        }
    }

    internal fun show(state: DockUiState) {
        this.state = state
    }
}
