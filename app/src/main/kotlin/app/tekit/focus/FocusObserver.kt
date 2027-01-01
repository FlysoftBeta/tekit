package app.tekit.focus

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import androidx.core.content.ContextCompat
import app.tekit.DockActivity
import app.tekit.PaneDockActivity
import app.tekit.SplitDockActivity
import app.tekit.TekitApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * Digital Wellbeing's foreground observation inside the shared accessibility service.
 *
 * The service owns the connection and forwards its lifecycle and window events here. This class
 * owns the observed interval, its minute checkpoints, the prompt start and the event subscription.
 */
internal class FocusObserver(private val host: AccessibilityService) {
    private val app get() = host.application as TekitApplication
    private val handler = Handler(Looper.getMainLooper())
    private var foreground: String? = null
    private var startWall = 0L
    private var startElapsed = 0L
    private var receiving = false
    private val scope = CoroutineScope(Dispatchers.Main.immediate + Job())
    private val homePackages by lazy {
        host.packageManager.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
            PackageManager.MATCH_DEFAULT_ONLY,
        ).mapTo(hashSetOf()) { it.activityInfo.packageName }
    }
    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = leaveForeground()
    }
    private val checkpoint = object : Runnable {
        override fun run() {
            flush()
            if (foreground != null) handler.postDelayed(this, MINUTE_MS)
        }
    }

    /** Starts observing on the main thread after the service has connected for the main user. */
    fun start() {
        if (receiving) return
        ContextCompat.registerReceiver(
            host, screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        receiving = true
        scope.launch {
            combine(app.focus.records, app.runtime.snapshotFlow) { record, snapshot ->
                val hydrated = snapshot.stateLoaded && !snapshot.state.notHydrated
                (record.enabled && hydrated) to (hydrated && Build.VERSION.SDK_INT == Build.VERSION_CODES.P)
            }.distinctUntilChanged().collect { (observeFocus, observeDock) ->
                if (!observeFocus) leaveForeground()
                host.serviceInfo = host.serviceInfo.apply {
                    eventTypes = if (observeFocus || observeDock) AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED else 0
                    if (observeDock) eventTypes = eventTypes or AccessibilityEvent.TYPE_WINDOWS_CHANGED or
                        AccessibilityEvent.TYPE_VIEW_FOCUSED
                }
            }
        }
    }

    /** Handles one event forwarded by the accessibility service. */
    fun onEvent(event: AccessibilityEvent) {
        if (!receiving || event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val snapshot = app.runtime.snapshot
        if (!app.focus.records.value.enabled || !snapshot.stateLoaded || snapshot.state.notHydrated) return
        if (host.getSystemService(KeyguardManager::class.java).isKeyguardLocked ||
            !host.getSystemService(PowerManager::class.java).isInteractive
        ) return
        val packageName = event.packageName?.toString() ?: return
        val className = event.className?.toString() ?: return
        if (!isActivity(packageName, className)) return

        if (packageName == host.packageName) {
            flush()
            handler.removeCallbacks(checkpoint)
            // Keep the underlying package across the focus prompt and Dock.
            if (className != FocusPromptActivity::class.java.name && className != DockActivity::class.java.name &&
                className != SplitDockActivity::class.java.name && className != PaneDockActivity::class.java.name
            ) {
                foreground = null
            }
            startElapsed = 0L
            return
        }

        val changed = packageName != foreground
        if (changed) leaveForeground()
        val wasPaused = startElapsed == 0L
        foreground = packageName
        if (packageName !in homePackages && wasPaused) {
            startElapsed = SystemClock.elapsedRealtime()
            startWall = System.currentTimeMillis()
            handler.postDelayed(checkpoint, MINUTE_MS)
        }
        if (changed && packageName !in homePackages &&
            packageName in snapshot.state.managedApps &&
            packageName in app.focus.records.value.selected &&
            app.focus.active() == null
        ) {
            runCatching {
                host.startActivity(FocusPromptActivity.intent(host, packageName))
            }.onFailure { Log.w("TekitFocus", "Could not open the focus prompt", it) }
        }
    }

    private fun isActivity(packageName: String, className: String): Boolean = try {
        @Suppress("DEPRECATION")
        host.packageManager.getActivityInfo(ComponentName(packageName, className), 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    private fun flush() {
        val current = foreground ?: return
        if (startElapsed == 0L) return
        val now = SystemClock.elapsedRealtime()
        val end = startWall + (now - startElapsed)
        app.focus.addUse(current, startWall, end)
        startWall = end
        startElapsed = now
    }

    private fun leaveForeground() {
        flush()
        handler.removeCallbacks(checkpoint)
        foreground = null
        startElapsed = 0L
    }

    /** The system interrupted accessibility; stop the current foreground interval. */
    fun interrupt() = leaveForeground()

    /** Stops observation and releases the receiver when the service is destroyed. */
    fun destroy() {
        scope.cancel()
        leaveForeground()
        if (receiving) {
            host.unregisterReceiver(screenOff)
            receiving = false
        }
    }
}
