package app.tekit

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.annotation.MainThread
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tekit.dock.DockCard
import app.tekit.dock.DockController
import app.tekit.dock.launchPackage
import app.tekit.focus.FocusPrompt
import app.tekit.focus.focusAppLabel
import app.tekit.ui.DockActions
import app.tekit.ui.DockScreen
import app.tekit.ui.LauncherApp
import app.tekit.ui.TekitTheme

/**
 * The dock over whatever app is in front. Long-press Home launches it because tekit-daemon
 * registered it as the system assistant, and exported entry points open it explicitly too.
 */
class DockActivity : ComponentActivity() {
    private val window = DockWindowGate()
    private var pendingLaunch by mutableStateOf<PendingLaunch?>(null)

    private val actions = object : DockActions {
        override fun open(card: DockCard) = openWithFocus(card.packageName) {
            DockController.open(card) { leave() }
        }
        override fun close(card: DockCard) = DockController.close(card)
        override fun forget(card: DockCard) = DockController.forgetCard(card)
        override fun closeAll() = DockController.closeAll()
        override fun launch(app: LauncherApp) = openWithFocus(app.packageName) {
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
        val app = application as TekitApplication
        val runtime = app.runtime
        if (runtime.configLoaded && !runtime.state.notHydrated) DockController.beginOpening()
        setProductContent(runtime) {
            TekitTheme {
                val state by DockController.state.collectAsStateWithLifecycle()
                DockScreen(state, actions, app.focus)
                pendingLaunch?.let { pending ->
                    val record by app.focus.records.collectAsStateWithLifecycle()
                    Dialog(
                        onDismissRequest = { pendingLaunch = null },
                        properties = DialogProperties(usePlatformDefaultWidth = false),
                    ) {
                        FocusPrompt(
                            appName = focusAppLabel(this, pending.packageName),
                            record = record,
                            onBack = { pendingLaunch = null },
                            onStart = { intent, minutes ->
                                if (app.focus.start(intent, minutes) || app.focus.active() != null) {
                                    pendingLaunch = null
                                    pending.launch()
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    private fun openWithFocus(packageName: String, launch: () -> Unit) {
        val app = application as TekitApplication
        val record = app.focus.records.value
        if (record.enabled && packageName in record.selected &&
            packageName in app.runtime.snapshot.state.managedApps && app.focus.active() == null
        ) {
            pendingLaunch = PendingLaunch(packageName, launch)
        } else {
            launch()
        }
    }

    private data class PendingLaunch(val packageName: String, val launch: () -> Unit)

    override fun onResume() {
        super.onResume()
        if (isFinishing || !AppIdentity.isMain(this)) return
        val snapshot = (application as TekitApplication).runtime.snapshot
        if (snapshot.stateLoaded && snapshot.state.notHydrated) {
            leave()
            return
        }
        window.onResumed()
        resumedDock = this
        if (snapshot.stateLoaded) DockController.refresh()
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
        if (isFinishing || !AppIdentity.isMain(this)) return
        val snapshot = (application as TekitApplication).runtime.snapshot
        if (snapshot.stateLoaded && snapshot.state.notHydrated) {
            leave()
            return
        }
        setIntent(intent)
        if (window.resetOnNewIntent() && snapshot.stateLoaded) {
            DockController.beginOpening()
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
