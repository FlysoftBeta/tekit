package app.tekit

import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import app.tekit.dock.DockCard
import app.tekit.dock.DockController
import app.tekit.dock.launchPackage
import app.tekit.ui.DockActions
import app.tekit.ui.DockScreen
import app.tekit.ui.LauncherApp
import app.tekit.ui.TekitTheme
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * The dock entry for the system assistant gesture.
 *
 * In the managed Primary it is the real dock over whatever app is in front: the Companion's
 * Assistant entry forwards here through the daemon's fixed `dock.open`. In the main-user Companion
 * it is only a trampoline that waits boundedly for the daemon and its companion session, asks the
 * daemon to open the managed Primary's dock and finishes; it composes no UI and holds no product
 * state. The management gate sends an unsupported placement to the read-only status page.
 */
class DockActivity : ManagementGatedActivity() {
    override val productEntry get() = ProductUiEntry.DOCK

    private val window = DockWindowGate()
    private var forwarding: Job? = null
    private var showsDock = false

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

    override fun onProductCreate(savedInstanceState: Bundle?) {
        val app = application as TekitApplication
        when (app.role) {
            RuntimeRole.PRIMARY -> showDock()
            RuntimeRole.COMPANION -> {
                val companion = checkNotNull(app.companionRuntime)
                forwarding = lifecycleScope.launch {
                    try {
                        companion.openPrimaryDock()
                    } finally {
                        finish()
                    }
                }
            }
            RuntimeRole.UNSUPPORTED -> finish()
        }
    }

    /** Composes the managed Primary's dock over the app in front. */
    private fun showDock() {
        showsDock = true
        enableEdgeToEdge()
        DockController.beginOpening()
        setContent {
            TekitTheme {
                val state by DockController.state.collectAsStateWithLifecycle()
                DockScreen(state, actions)
            }
        }
    }

    override fun onProductResume() {
        if (!showsDock) return
        window.onResumed()
        DockController.refresh()
    }

    override fun onPause() {
        if (showsDock) window.onPaused()
        super.onPause()
    }

    /**
     * A second ASSIST reaches the singleTop activity instead of creating a window. While the dock
     * is already the visible window the board stays as it is; a window that was covered or paused
     * must not show the previous board while it loads, so only that case starts a new opening.
     */
    override fun onProductNewIntent(intent: Intent) {
        if (showsDock && window.resetOnNewIntent()) {
            DockController.beginOpening()
        }
    }

    override fun onProductAccessLost() {
        forwarding?.cancel()
    }

    /** The dock animates itself; the window leaves without the default activity transition. */
    @Suppress("DEPRECATION")
    private fun leave() {
        finish()
        overridePendingTransition(0, 0)
    }
}

/**
 * Whether a new ASSIST that reaches an existing assistant activity starts a new board.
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
