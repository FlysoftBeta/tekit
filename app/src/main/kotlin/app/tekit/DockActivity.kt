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
import app.tekit.dock.DockWindowGate
import app.tekit.dock.launchPackage
import app.tekit.sharing.CompanionConnectionActivity
import app.tekit.ui.DockActions
import app.tekit.ui.DockScreen
import app.tekit.ui.LauncherApp
import app.tekit.ui.ManagementGatedActivity
import app.tekit.ui.TekitTheme
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * The Dock entry for Assistant and launcher requests.
 *
 * Primary shows Dock over the foreground app. Companion forwards the request over its live
 * Primary connection and opens connection status when a launcher request is declined.
 */
class DockActivity : ManagementGatedActivity() {
    override val requiredRole: RuntimeRole? get() = null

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
                val fromLauncher = intent.action == Intent.ACTION_MAIN
                forwarding = lifecycleScope.launch {
                    try {
                        val opened = companion.openPrimaryDock()
                        if (fromLauncher && !opened && checkManagementAccess()) {
                            startActivity(
                                CompanionConnectionActivity.intent(this@DockActivity)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                            )
                        }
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
