package app.tekit

import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tekit.dock.DockCard
import app.tekit.dock.DockController
import app.tekit.dock.launchPackage
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.Methods
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import app.tekit.ui.DockActions
import app.tekit.ui.DockScreen
import app.tekit.ui.LauncherApp
import app.tekit.ui.TekitTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private const val TAG = "DockActivity"

/** What a DockActivity start does in the resolved [RuntimeRole]. */
internal enum class DockEntryAction {
    /** The managed Primary hosts the real dock UI. */
    SHOW_DOCK,

    /** The main-user Companion forwards the ASSIST entry to the managed Primary. */
    FORWARD_TO_PRIMARY,

    /** The main-user Companion waits boundedly for the daemon connection before forwarding. */
    WAIT_FOR_DAEMON,

    /** No dock is shown. */
    FINISH,
}

/** The role and daemon table of the dock entry. */
internal object DockEntryPolicy {
    fun action(role: RuntimeRole?, daemonConnected: Boolean): DockEntryAction = when (role) {
        RuntimeRole.PRIMARY -> DockEntryAction.SHOW_DOCK
        RuntimeRole.COMPANION ->
            if (daemonConnected) DockEntryAction.FORWARD_TO_PRIMARY else DockEntryAction.WAIT_FOR_DAEMON
        RuntimeRole.UNSUPPORTED, null -> DockEntryAction.FINISH
    }
}

/**
 * The bounded wait of the Companion trampoline for the daemon and its companion session.
 *
 * The daemon's companion session becomes visible only after its bridge attaches, so a connected
 * registry can still answer `dock.open` with an attach-race failure for a moment. The trampoline
 * retries those failures and keeps waiting for a daemon while [hasTimeLeft] holds; a daemon that is
 * still hashing the APK during its attach gets a longer, still bounded, window.
 */
internal object DockCompanionWait {
    const val TIMEOUT_MS = 5_000L
    const val ATTACHING_TIMEOUT_MS = 60_000L
    const val POLL_INTERVAL_MS = 100L

    fun timeoutMs(attaching: Boolean): Long = if (attaching) ATTACHING_TIMEOUT_MS else TIMEOUT_MS

    fun hasTimeLeft(elapsedMs: Long, attaching: Boolean): Boolean =
        elapsedMs < timeoutMs(attaching)

    /** Whether a failed `dock.open` can be retried while the companion session attaches. */
    fun isRetryable(code: ErrorCode): Boolean =
        code == ErrorCode.UNAVAILABLE ||
            code == ErrorCode.DISCONNECTED ||
            code == ErrorCode.PERMISSION_DENIED
}

/**
 * The dock entry for the system assistant gesture.
 *
 * In the managed Primary it is the real dock over whatever app is in front: the Companion's
 * Assistant entry forwards here through the daemon's fixed `dock.open`. In the main-user Companion
 * it is only a trampoline that waits boundedly for the daemon and its companion session, asks the
 * daemon to open the managed Primary's dock and finishes; it composes no UI and holds no product
 * state. An Unsupported user, or a Companion whose daemon does not become available in time,
 * finishes without opening anything.
 */
class DockActivity : ComponentActivity() {
    private val window = DockWindowGate()
    private val trampoline = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val tekit = application as? TekitApplication
        when (DockEntryPolicy.action(tekit?.role, DaemonRegistry.isConnected())) {
            DockEntryAction.SHOW_DOCK -> showDock()
            DockEntryAction.FORWARD_TO_PRIMARY, DockEntryAction.WAIT_FOR_DAEMON -> {
                val runtime = tekit?.runtime
                if (runtime == null) finish() else forwardToPrimary(runtime)
            }
            DockEntryAction.FINISH -> finish()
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

    /**
     * Waits for the daemon and its companion session within the bounded window, asks the daemon to
     * open the fixed DockActivity in the managed Primary and leaves the Companion's assistant
     * window. A failed or unavailable daemon leaves no fallback UI.
     */
    private fun forwardToPrimary(runtime: ProductRuntime) {
        trampoline.launch {
            val startedAt = SystemClock.elapsedRealtime()
            try {
                while (isActive) {
                    if (!DaemonRegistry.isConnected()) {
                        if (
                            !DockCompanionWait.hasTimeLeft(
                                elapsedMs = SystemClock.elapsedRealtime() - startedAt,
                                attaching = DaemonRegistry.isAttaching(),
                            )
                        ) {
                            Log.w(TAG, "the daemon did not connect before the dock wait ended")
                            break
                        }
                        delay(DockCompanionWait.POLL_INTERVAL_MS)
                        continue
                    }
                    try {
                        runtime.daemonClient.call(Methods.DockOpen, Unit)
                        break
                    } catch (failure: RpcException) {
                        val elapsedMs = SystemClock.elapsedRealtime() - startedAt
                        if (
                            !DockCompanionWait.isRetryable(failure.code) ||
                            !DockCompanionWait.hasTimeLeft(elapsedMs, DaemonRegistry.isAttaching())
                        ) {
                            Log.w(
                                TAG,
                                "could not open the managed dock: ${failure.describe()}",
                                failure,
                            )
                            break
                        }
                        delay(DockCompanionWait.POLL_INTERVAL_MS)
                    }
                }
            } finally {
                finish()
            }
        }
    }

    override fun onResume() {
        super.onResume()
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
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (showsDock && window.resetOnNewIntent()) {
            DockController.beginOpening()
        }
    }

    override fun onDestroy() {
        trampoline.cancel()
        super.onDestroy()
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
