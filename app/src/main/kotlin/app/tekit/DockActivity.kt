package app.tekit

import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.annotation.MainThread
import androidx.compose.runtime.getValue
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import app.tekit.dock.DockCard
import app.tekit.dock.DockController
import app.tekit.dock.DockCardState
import app.tekit.dock.DockTasks
import app.tekit.dock.FloatingHandoff
import app.tekit.dock.BLUETOOTH_SHORTCUT
import app.tekit.dock.launchPackage
import app.tekit.focus.FocusPrompt
import app.tekit.focus.focusAppLabel
import app.tekit.protocol.DockPanePosition
import app.tekit.protocol.DockSplitApp
import app.tekit.protocol.DockSplitSide
import app.tekit.protocol.Endpoints
import app.tekit.protocol.FloatingAvailability
import app.tekit.ui.DockActions
import app.tekit.ui.DockScreen
import app.tekit.ui.LauncherApp
import app.tekit.ui.TekitTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * The dock over whatever app is in front. Long-press Home launches it because tekit-daemon
 * registered it as the system assistant, and exported entry points open it explicitly too.
 */
open class DockActivity : ComponentActivity() {
    protected open val secondPanePicker = false
    private val window = DockWindowGate()
    private var pendingLaunch by mutableStateOf<PendingLaunch?>(null)
    private var inPane by mutableStateOf(false)
    private var routing by mutableStateOf(false)
    private var requesting by mutableStateOf(false)
    private var floatingAvailable by mutableStateOf(false)
    private val sheetOwner = Any()
    private val runtime get() = (application as TekitApplication).runtime

    private val actions = object : DockActions {
        override fun open(card: DockCard) = openWithFocus(card.packageName) {
            if (inPane && card.packageName.canSplit()) pick(card.splitApp())
            else if (!inPane) DockController.open(card) { leave() }
        }
        override fun close(card: DockCard) = DockController.close(card)
        override fun forget(card: DockCard) = DockController.forgetCard(card)
        override fun closeAll() = DockController.closeAll()
        override fun launch(app: LauncherApp) = openWithFocus(app.packageName) {
            if (inPane) {
                if (app.packageName.canSplit()) pick(DockSplitApp(app.packageName), fromDrawer = true)
            } else {
                DockController.launchedFromDrawer(app.packageName)
                launchPackage(app.packageName)
                leave()
            }
        }
        override fun split(card: DockCard, side: DockSplitSide) = startSplit(card.splitApp(), side)
        override fun split(app: LauncherApp, side: DockSplitSide) = startSplit(DockSplitApp(app.packageName), side)
        override fun canFloat(packageName: String): Boolean = floatingAvailable && !inPane &&
            !requesting && packageName.canSplit() && packageName != Endpoints.ENGINEER_MODE_PACKAGE
        override fun openFloating(card: DockCard) = startFloating(card.splitApp(), card.title)
        override fun openFloating(app: LauncherApp) = startFloating(DockSplitApp(app.packageName), app.label)
        override fun setPinned(app: LauncherApp, pinned: Boolean) = DockController.setPinned(app.packageName, pinned)
        override fun reorderPinned(order: List<String>) = DockController.reorderPinned(order)
        override fun dismiss() {
            if (secondPanePicker && inPane) {
                request { runtime.daemonClient.dockSplitCancel(taskId) }
            } else {
                leave()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!AppIdentity.isMain(this)) {
            finish()
            return
        }
        if (keepPickerVisible()) return
        enableEdgeToEdge()
        inPane = supportsDockSplit && isInMultiWindowMode
        val app = application as TekitApplication
        val runtime = app.runtime
        if (runtime.configLoaded && !runtime.state.notHydrated) DockController.beginOpening()
        routeToFocusedPane(intent)
        setProductContent(runtime) {
            TekitTheme {
                if (routing) return@TekitTheme
                val state by DockController.state.collectAsStateWithLifecycle()
                val status by runtime.snapshotFlow.collectAsStateWithLifecycle()
                val overlayConnected by TekitAccessibilityService.connected.collectAsStateWithLifecycle()
                SideEffect {
                    floatingAvailable = status.daemonConnected && status.floating == FloatingAvailability.READY && overlayConnected
                }
                DockScreen(
                    state = state,
                    actions = actions,
                    focus = app.focus,
                    inPane = inPane,
                    secondPanePicker = secondPanePicker,
                    canStartSplit = supportsDockSplit && status.daemonConnected && !inPane && !requesting,
                    onSheetBounds = {
                        if (supportsDockSplit && !isFinishing) runtime.floatingWindows.setDockSheet(sheetOwner)
                    },
                )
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

    private fun routeToFocusedPane(intent: Intent) {
        if (!inPane || secondPanePicker || intent.getBooleanExtra(Endpoints.EXTRA_DOCK_PANE_ROUTED, false)) return
        val position = TekitAccessibilityService.lastDockPaneCenter() ?: return
        routing = true
        lifecycleScope.launch {
            try {
                if (runtime.daemonClient.dockFollowFocus(DockPanePosition(position.x, position.y, taskId))) leave()
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                Log.w(TAG, "could not follow split-screen focus", failure)
            } finally {
                routing = false
            }
        }
    }

    private fun DockCard.splitApp(): DockSplitApp =
        DockSplitApp(packageName, (state as? DockCardState.Task)?.taskIds?.firstOrNull())

    private fun String.canSplit(): Boolean = this != packageName && this != BLUETOOTH_SHORTCUT

    private fun startSplit(app: DockSplitApp, side: DockSplitSide) {
        if (inPane || !supportsDockSplit || !app.packageName.canSplit()) return
        openWithFocus(app.packageName) {
            request {
                runtime.floatingWindows.startSplit(app, side)
            }
        }
    }

    private fun pick(app: DockSplitApp, fromDrawer: Boolean = false) = request {
        runtime.floatingWindows.pickSplit(app, taskId)
        if (fromDrawer) DockController.launchedFromDrawer(app.packageName)
    }

    private fun startFloating(app: DockSplitApp, label: String) {
        if (!actions.canFloat(app.packageName)) return
        openWithFocus(app.packageName) {
            request(R.string.floating_failed) {
                val state = DockController.state.value
                val board = (state.tasks as? DockTasks.Ready)?.board
                val floating = runtime.floatingWindows
                val handoff = board?.covered?.takeIf { it.splitApp() == app }?.let {
                    val detached = floating.taskIds()
                    val previous = board.cards.firstOrNull { card ->
                        val task = card.splitApp().taskId
                        task != null && task !in detached
                    }
                    FloatingHandoff(previous?.let { card -> state.thumbnails[card.key]?.image })
                }
                floating.open(app, label, handoff)
            }
        }
    }

    private fun request(errorMessage: Int = R.string.dock_split_failed, block: suspend () -> Unit) {
        if (requesting) return
        requesting = true
        lifecycleScope.launch {
            try {
                block()
                leave()
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                Log.w(TAG, "Dock task request failed", failure)
                Toast.makeText(this@DockActivity, getString(errorMessage, failure.message.orEmpty()),
                    Toast.LENGTH_LONG).show()
            } finally {
                requesting = false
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

    override fun onStart() {
        super.onStart()
        if (secondPanePicker && !isFinishing) visiblePicker = this
    }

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

    override fun onStop() {
        if (visiblePicker === this) visiblePicker = null
        if (supportsDockSplit && AppIdentity.isMain(this)) runtime.floatingWindows.clearDockSheet(sheetOwner)
        super.onStop()
    }

    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        inPane = supportsDockSplit && isInMultiWindowMode
        if (secondPanePicker && !inPane && !requesting) leave()
    }

    /**
     * A second ASSIST reaches the singleTop activity instead of creating a window. While the dock
     * is already the visible window the board stays as it is; a window that was covered or paused
     * must not show the previous board while it loads, so only that case starts a new opening.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (isFinishing || !AppIdentity.isMain(this)) return
        if (keepPickerVisible()) return
        val snapshot = (application as TekitApplication).runtime.snapshot
        if (snapshot.stateLoaded && snapshot.state.notHydrated) {
            leave()
            return
        }
        setIntent(intent)
        routeToFocusedPane(intent)
        if (window.resetOnNewIntent() && snapshot.stateLoaded) {
            DockController.beginOpening()
        }
    }

    private fun keepPickerVisible(): Boolean {
        if (secondPanePicker || !hasVisiblePicker()) return false
        leave()
        return true
    }

    /** The dock animates itself; the window leaves without the default activity transition. */
    @Suppress("DEPRECATION")
    private fun leave() {
        if (isFinishing) return
        if (supportsDockSplit) runtime.floatingWindows.clearDockSheet(sheetOwner)
        finish()
        overridePendingTransition(0, 0)
    }

    companion object {
        private const val TAG = "tekit-dock"
        private var resumedDock: DockActivity? = null
        private var visiblePicker: DockActivity? = null

        private val supportsDockSplit get() = Build.VERSION.SDK_INT == Build.VERSION_CODES.P

        private fun hasVisiblePicker(): Boolean =
            visiblePicker?.let { !it.isFinishing && it.isInMultiWindowMode } == true

        @MainThread
        internal fun closeFromActionKey(): Boolean {
            if (hasVisiblePicker()) return true
            val dock = resumedDock ?: return false
            if (!dock.isFinishing) dock.actions.dismiss()
            return true
        }
    }
}

class PaneDockActivity : DockActivity()

class SplitDockActivity : DockActivity() {
    override val secondPanePicker = true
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
