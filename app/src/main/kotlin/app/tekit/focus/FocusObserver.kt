package app.tekit.focus

import android.accessibilityservice.AccessibilityService
import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.PendingIntent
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
import android.os.UserManager
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import androidx.core.content.ContextCompat
import app.tekit.ActivationController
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
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.time.ZonedDateTime

/** Owns the foreground observation, scheduled focus prompts and idle timer for the main user. */
internal class FocusObserver(private val host: AccessibilityService) {
    private val app get() = host.application as TekitApplication
    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(Dispatchers.Main.immediate + Job())
    private val countdown = FocusCountdownOverlay(host)
    private val idleTimer = IdlePauseTimer()
    private val power by lazy { host.getSystemService(PowerManager::class.java) }
    private val keyguard by lazy { host.getSystemService(KeyguardManager::class.java) }
    private val alarms by lazy { host.getSystemService(AlarmManager::class.java) }
    private val idleAlarm by lazy {
        PendingIntent.getBroadcast(
            host, 0, Intent(IDLE_ALARM).setPackage(host.packageName), PendingIntent.FLAG_IMMUTABLE,
        )
    }
    private var receiving = false
    private var tracking = false
    private var foreground: String? = null
    private var foregroundWindow = -1
    private var startWall = 0L
    private var startElapsed = 0L
    private var alarmAt: Long? = null
    private var nextPromptAttempt = 0L
    private val homePackages by lazy {
        host.packageManager.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
            PackageManager.MATCH_DEFAULT_ONLY,
        ).mapTo(hashSetOf()) { it.activityInfo.packageName }
    }
    private val refresh = Runnable { reconcile() }
    private val screenAndClock = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF) leaveForeground()
            startTracking()
            reconcile()
        }
    }
    private val alarmReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            alarmAt = null
            val job = reconcile() ?: return
            val pending = goAsync()
            var finished = false
            val finish = Runnable {
                if (!finished) {
                    finished = true
                    pending.finish()
                }
            }
            handler.postDelayed(finish, 8_000)
            job.invokeOnCompletion {
                handler.post {
                    handler.removeCallbacks(finish)
                    finish.run()
                }
            }
        }
    }
    private val checkpoint = object : Runnable {
        override fun run() {
            flush()
            if (startElapsed != 0L) handler.postDelayed(this, MINUTE_MS)
        }
    }

    fun start() {
        if (receiving) return
        val screenAndClockActions = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_USER_UNLOCKED)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        ContextCompat.registerReceiver(host, screenAndClock, screenAndClockActions, ContextCompat.RECEIVER_EXPORTED)
        ContextCompat.registerReceiver(host, alarmReceiver, IntentFilter(IDLE_ALARM), ContextCompat.RECEIVER_NOT_EXPORTED)
        receiving = true
        startTracking()
    }

    private fun startTracking() {
        if (tracking || !host.getSystemService(UserManager::class.java).isUserUnlocked) return
        tracking = true
        scope.launch {
            app.runtime.snapshotFlow.map { it.stateLoaded && !it.state.notHydrated }.distinctUntilChanged()
                .collect { active ->
                    if (!active) leaveForeground()
                    host.serviceInfo = host.serviceInfo.apply {
                        eventTypes = if (active) {
                            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or AccessibilityEvent.TYPE_WINDOWS_CHANGED
                        } else 0
                        if (active && Build.VERSION.SDK_INT == Build.VERSION_CODES.P) {
                            eventTypes = eventTypes or AccessibilityEvent.TYPE_VIEW_FOCUSED
                        }
                    }
                }
        }
        scope.launch {
            val focus = app.focus.records.map { it.lease to it.selected }.distinctUntilChanged()
            val runtime = app.runtime.snapshotFlow.map {
                Triple(it.stateLoaded && !it.state.notHydrated, it.state.managedApps, it.daemonStatus != null)
            }.distinctUntilChanged()
            combine(focus, app.focus.schedule, runtime, app.runtime.floatingWindows.foregroundPackages) { _, _, _, _ -> Unit }
                .collect { reconcile() }
        }
    }

    fun onEvent(event: AccessibilityEvent) {
        if (!tracking || !isActive()) return
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                observeActivity(event)
                queueRefresh()
            }
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> {
                val relevant = AccessibilityEvent.WINDOWS_CHANGE_ADDED or AccessibilityEvent.WINDOWS_CHANGE_REMOVED or
                    AccessibilityEvent.WINDOWS_CHANGE_ACTIVE or AccessibilityEvent.WINDOWS_CHANGE_FOCUSED
                if (event.windowChanges and relevant != 0) queueRefresh()
            }
        }
    }

    private fun queueRefresh() {
        handler.removeCallbacks(refresh)
        handler.post(refresh)
    }

    private fun observeActivity(event: AccessibilityEvent) {
        if (!screenUsable()) return
        val packageName = event.packageName?.toString() ?: return
        val className = event.className?.toString() ?: return
        if (!isActivity(packageName, className)) return
        if (packageName == host.packageName) {
            flush()
            handler.removeCallbacks(checkpoint)
            if (className != FocusPromptActivity::class.java.name && className != DockActivity::class.java.name &&
                className != SplitDockActivity::class.java.name && className != PaneDockActivity::class.java.name
            ) foreground = null
            startElapsed = 0L
            return
        }

        if (packageName != foreground) leaveForeground()
        foreground = packageName
        foregroundWindow = event.windowId
        if (packageName !in homePackages && startElapsed == 0L) {
            startElapsed = SystemClock.elapsedRealtime()
            startWall = System.currentTimeMillis()
            handler.postDelayed(checkpoint, MINUTE_MS)
        }
    }

    private fun reconcile(): Job? {
        handler.removeCallbacks(refresh)
        val now = SystemClock.elapsedRealtime()
        if (!tracking || !isActive()) {
            countdown.hide()
            idleTimer.nextAttempt(now, null)
            nextPromptAttempt = 0
            scheduleAlarm(null)
            return null
        }

        val wall = ZonedDateTime.now()
        val schedule = app.focus.schedule.value
        val period = schedule.at(wall)
        val boundary = now + (schedule.nextBoundary(wall).toEpochMilli() - wall.toInstant().toEpochMilli())
        val usable = screenUsable()
        val visiblePackages = if (usable) visiblePackages() else emptySet()
        val managed = app.runtime.snapshot.state.managedApps
        val idleMinutes = period.idleMinutes.takeIf { period.autoPause && visiblePackages.none { it in managed } }
        var pauseAt = idleTimer.nextAttempt(now, idleMinutes)
        var job: Job? = null
        if (pauseAt != null && now >= pauseAt) {
            idleTimer.attempted(now)
            pauseAt = idleTimer.nextAttempt(now, idleMinutes)
            if (app.runtime.snapshot.daemonStatus != null) {
                job = app.runtime.dehydrateWhenIdle(::stillIdle)
            }
        }

        val focusAt = reconcileFocus(now, usable, period, visiblePackages)
        val next = listOfNotNull(boundary, pauseAt, focusAt).min()
        if (power.isInteractive) {
            scheduleAlarm(null)
            handler.postDelayed(refresh, (next - now).coerceAtLeast(1))
        } else {
            scheduleAlarm(minOf(boundary, pauseAt ?: boundary))
        }
        return job
    }

    private fun reconcileFocus(now: Long, usable: Boolean, period: UsagePeriod, packages: Set<String>): Long? {
        val record = app.focus.records.value
        val lease = record.lease
        val active = record.active(now, app.focus.boot)
        if (!usable || FocusPromptActivity.isVisible) {
            countdown.hide()
            return null
        }
        if (active != null) {
            val warning = active.deadline - FOCUS_WARNING_MS
            if (now >= warning) countdown.show(active) else countdown.hide()
            return if (now < warning) warning else active.deadline
        }
        countdown.hide()
        val managed = app.runtime.snapshot.state.managedApps
        val target = if (period.requireFocus) {
            packages.firstOrNull { it in managed && it in record.selected && it !in homePackages }
        } else null
        val expired = lease?.takeIf { it.notifyOnExpiry && it.boot == app.focus.boot && now >= it.deadline }?.deadline
        if (target == null && expired == null) {
            nextPromptAttempt = 0L
            return null
        }
        if (now >= nextPromptAttempt) {
            nextPromptAttempt = now + 1_500
            if (!ActivationController.isRunning()) {
                runCatching { host.startActivity(FocusPromptActivity.intent(host, target, expired)) }
                    .onFailure { Log.w("TekitFocus", "Could not open the focus prompt", it) }
            }
        }
        return nextPromptAttempt
    }

    private fun stillIdle(): Boolean {
        if (!tracking || !isActive()) return false
        val period = app.focus.schedule.value.at(ZonedDateTime.now())
        val managed = app.runtime.snapshot.state.managedApps
        val idle = !screenUsable() || visiblePackages().none { it in managed }
        return idleTimer.isDue(SystemClock.elapsedRealtime(), period.idleMinutes.takeIf { period.autoPause && idle })
    }

    private fun scheduleAlarm(deadline: Long?) {
        if (deadline == alarmAt) return
        if (deadline == null) {
            alarms.cancel(idleAlarm)
        } else if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarms.canScheduleExactAlarms()) {
            try {
                alarms.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, deadline, idleAlarm)
            } catch (_: SecurityException) {
                alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, deadline, idleAlarm)
            }
        } else {
            alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, deadline, idleAlarm)
        }
        alarmAt = deadline
    }

    @Suppress("DEPRECATION")
    private fun visiblePackages(): Set<String> {
        val packages = linkedSetOf<String>()
        val windows = host.windows
        val applications = windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        try {
            for (window in applications.sortedByDescending { it.isFocused }) {
                val root = window.root
                try {
                    val packageName = root?.packageName?.toString() ?: foreground.takeIf { window.id == foregroundWindow }
                    packageName?.let(packages::add)
                } finally {
                    root?.recycle()
                }
            }
            if (packages.isEmpty()) foreground?.let(packages::add)
        } finally {
            windows.forEach { it.recycle() }
        }
        packages += app.runtime.floatingWindows.foregroundPackages.value
        packages.remove(host.packageName)
        return packages
    }

    private fun screenUsable() = power.isInteractive && !keyguard.isKeyguardLocked

    private fun isActive() = app.runtime.snapshot.let { it.stateLoaded && !it.state.notHydrated }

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
        foregroundWindow = -1
        startElapsed = 0L
    }

    fun interrupt() = leaveForeground()

    fun destroy() {
        scope.cancel()
        leaveForeground()
        handler.removeCallbacks(refresh)
        countdown.hide()
        scheduleAlarm(null)
        if (receiving) {
            host.unregisterReceiver(screenAndClock)
            host.unregisterReceiver(alarmReceiver)
            receiving = false
        }
        tracking = false
    }

    private companion object {
        const val IDLE_ALARM = "app.tekit.focus.IDLE_ALARM"
    }
}
