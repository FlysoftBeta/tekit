package app.tekit

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.annotation.MainThread
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tekit.dock.DockCard
import app.tekit.dock.DockController
import app.tekit.dock.launchPackage
import app.tekit.ui.DockActions
import app.tekit.ui.DockScreen
import app.tekit.ui.HydrationWaitScreen
import app.tekit.ui.LauncherApp
import app.tekit.ui.TekitTheme

/**
 * The dock over whatever app is in front. Long-press Home launches it because tekit-daemon
 * registered it as the system assistant, and the launcher entry [MainActivity] opens it too.
 */
class DockActivity : ComponentActivity() {
    private val window = DockWindowGate()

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
        if (!AppIdentity.isMain(this)) {
            finish()
            return
        }
        enableEdgeToEdge()
        val runtime = (application as TekitApplication).runtime
        if (runtime.configLoaded && !runtime.state.notHydrated) DockController.beginOpening()
        setContent {
            TekitTheme {
                val snapshot by runtime.snapshotFlow.collectAsStateWithLifecycle()
                if (!snapshot.stateLoaded || snapshot.state.notHydrated) {
                    HydrationWaitScreen(snapshot, onRefresh = runtime::refreshHydration)
                } else {
                    val state by DockController.state.collectAsStateWithLifecycle()
                    DockScreen(state, actions)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (!AppIdentity.isMain(this)) return
        window.onResumed()
        resumedDock = this
        val runtime = (application as TekitApplication).runtime
        if (runtime.configLoaded && !runtime.state.notHydrated) DockController.refresh()
    }

    override fun onPause() {
        if (resumedDock === this) resumedDock = null
        window.onPaused()
        super.onPause()
    }

    /**
     * A second ASSIST reaches the singleTop activity instead of creating a window. While the dock
     * is already the visible window the board stays as it is; a window that was covered or paused
     * must not show the previous board while it loads, so only that case starts a new opening.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (!AppIdentity.isMain(this)) return
        setIntent(intent)
        if (window.resetOnNewIntent()) {
            val runtime = (application as TekitApplication).runtime
            if (runtime.configLoaded && !runtime.state.notHydrated) DockController.beginOpening()
        }
    }

    /** The dock animates itself; the window leaves without the default activity transition. */
    @Suppress("DEPRECATION")
    private fun leave() {
        finish()
        overridePendingTransition(0, 0)
    }

    companion object {
        private var resumedDock: DockActivity? = null

        @MainThread
        internal fun closeFromActionKey(): Boolean {
            val dock = resumedDock ?: return false
            if (!dock.isFinishing) dock.leave()
            return true
        }
    }
}

/**
 * Whether a new ASSIST that reaches the existing assistant activity starts a new board.
 *
 * The activity owns the gate: [onResumed] and [onPaused] follow the window, and [resetOnNewIntent]
 * is asked before the board is replaced. While the window is resumed the dock is already showing
 * the current board, so the request is ignored; on the way back it is reset.
 */
internal class DockWindowGate {
    private var resumed = false

    fun onResumed() {
        resumed = true
    }

    fun onPaused() {
        resumed = false
    }

    fun resetOnNewIntent(): Boolean = !resumed
}
