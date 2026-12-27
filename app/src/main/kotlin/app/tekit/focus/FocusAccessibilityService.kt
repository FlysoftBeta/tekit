package app.tekit.focus

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import androidx.core.content.ContextCompat
import app.tekit.AppIdentity
import app.tekit.DockActivity
import app.tekit.TekitApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

class FocusAccessibilityService : AccessibilityService() {
    private val app get() = application as TekitApplication
    private val handler = Handler(Looper.getMainLooper())
    private var foreground: String? = null
    private var startWall = 0L
    private var startElapsed = 0L
    private var receiving = false
    private val scope = CoroutineScope(Dispatchers.Main.immediate + Job())
    private val homePackages by lazy {
        packageManager.queryIntentActivities(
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

    override fun onServiceConnected() {
        if (!AppIdentity.isMain(this)) return
        connected.value = true
        if (!receiving) {
            ContextCompat.registerReceiver(
                this, screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            receiving = true
            scope.launch {
                combine(app.focus.records, app.runtime.snapshotFlow) { record, snapshot ->
                    record.enabled && snapshot.stateLoaded && !snapshot.state.notHydrated
                }.distinctUntilChanged().collect { enabled ->
                    if (!enabled) leaveForeground()
                    serviceInfo = serviceInfo.apply {
                        eventTypes = if (enabled) AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED else 0
                    }
                }
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (!receiving || event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val snapshot = app.runtime.snapshot
        if (!app.focus.records.value.enabled || !snapshot.stateLoaded || snapshot.state.notHydrated) return
        if (getSystemService(KeyguardManager::class.java).isKeyguardLocked ||
            !getSystemService(PowerManager::class.java).isInteractive
        ) return
        val packageName = event.packageName?.toString() ?: return
        val className = event.className?.toString() ?: return
        if (!isActivity(packageName, className)) return

        if (packageName == this.packageName) {
            flush()
            handler.removeCallbacks(checkpoint)
            // Keep the underlying package across the focus prompt and Dock.
            if (className != FocusPromptActivity::class.java.name && className != DockActivity::class.java.name) {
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
                startActivity(FocusPromptActivity.intent(this, packageName))
            }.onFailure { Log.w("TekitFocus", "Could not open the focus prompt", it) }
        }
    }

    private fun isActivity(packageName: String, className: String): Boolean = try {
        @Suppress("DEPRECATION")
        packageManager.getActivityInfo(ComponentName(packageName, className), 0)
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

    override fun onInterrupt() = leaveForeground()

    override fun onDestroy() {
        scope.cancel()
        leaveForeground()
        if (receiving) {
            unregisterReceiver(screenOff)
            connected.value = false
            receiving = false
        }
        super.onDestroy()
    }

    companion object {
        internal val connected = MutableStateFlow(false)
    }
}
