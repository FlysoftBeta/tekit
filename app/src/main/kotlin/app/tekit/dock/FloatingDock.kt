package app.tekit.dock

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AppOpsManager
import android.app.Application
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.database.ContentObserver
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import androidx.core.content.ContextCompat
import app.tekit.DockActivity
import app.tekit.ManagedProfilePointer
import app.tekit.ManagementAuthority
import app.tekit.R
import app.tekit.UnlockState
import app.tekit.state.AppState
import app.tekit.state.DockOpenMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** Owns the Primary process's floating Dock button while its saved mode selects it. */
internal object FloatingDock {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    fun start(application: Application, states: Flow<AppState>) {
        scope.launch {
            states.map { it.dockOpenMode }.distinctUntilChanged().collectLatest { mode ->
                if (mode == DockOpenMode.OVERLAY) FloatingDockWindow(application).watch()
            }
        }
    }
}

private const val TAG = "FloatingDock"
private const val WINDOW_TYPE = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
private const val BUTTON_SIZE_DP = 48
private const val EDGE_MARGIN_DP = 8
private const val OBSERVER_RETRY_MS = 5_000L

internal fun canDrawDockOverlay(context: Context): Boolean = try {
    Settings.canDrawOverlays(context)
} catch (failure: RuntimeException) {
    Log.w(TAG, "Could not read floating Dock overlay permission", failure)
    false
}

internal suspend fun registerFloatingDockObserver(
    register: () -> Unit,
    onFailure: (RuntimeException) -> Unit,
) {
    while (true) {
        currentCoroutineContext().ensureActive()
        try {
            register()
            return
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: RuntimeException) {
            onFailure(failure)
        }
        delay(OBSERVER_RETRY_MS)
    }
}

/** All callbacks that change the window run on the main thread. */
private class FloatingDockWindow(private val application: Application) {
    private val main = Handler(Looper.getMainLooper())
    private val authority = ManagementAuthority(application)
    private var watching = false
    private var attached: AttachedButton? = null
    private var position: Point? = null
    private var visibleDock: DockActivity? = null

    private val events = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_CONFIGURATION_CHANGED) detach()
            refresh()
        }
    }
    private val pointer = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean) = refresh()
    }
    private val appOp = AppOpsManager.OnOpChangedListener { _, _ -> main.post { refresh() } }

    private val activities = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityResumed(activity: Activity) {
            if (activity is DockActivity) visibleDock = activity
            refresh()
        }

        override fun onActivityStopped(activity: Activity) {
            if (visibleDock !== activity) return
            visibleDock = null
            refresh()
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }

    suspend fun watch() {
        var attemptedEvents = false
        var attemptedPointer = false
        var appOps: AppOpsManager? = null
        try {
            registerObserver("activity lifecycle") { application.registerActivityLifecycleCallbacks(activities) }
            attemptedEvents = true
            registerObserver("profile and screen broadcasts") {
                ContextCompat.registerReceiver(
                    application,
                    events,
                    IntentFilter(DevicePolicyManager.ACTION_PROFILE_OWNER_CHANGED).apply {
                        addAction(DevicePolicyManager.ACTION_DEVICE_OWNER_CHANGED)
                        addAction(Intent.ACTION_USER_UNLOCKED)
                        addAction(Intent.ACTION_USER_PRESENT)
                        addAction(Intent.ACTION_SCREEN_ON)
                        addAction(Intent.ACTION_SCREEN_OFF)
                        addAction(Intent.ACTION_CONFIGURATION_CHANGED)
                    },
                    ContextCompat.RECEIVER_EXPORTED,
                )
            }
            attemptedPointer = true
            registerObserver("managed profile selection") {
                application.contentResolver.registerContentObserver(ManagedProfilePointer.uri, false, pointer)
            }
            registerObserver("overlay permission") {
                val manager = checkNotNull(application.getSystemService(AppOpsManager::class.java)) {
                    "AppOpsManager is unavailable"
                }
                appOps = manager
                manager.startWatchingMode(AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, application.packageName, appOp)
            }
            watching = true
            refresh()
            awaitCancellation()
        } finally {
            watching = false
            detach()
            appOps?.let { manager ->
                release("stop watching floating Dock overlay permission") { manager.stopWatchingMode(appOp) }
            }
            if (attemptedPointer) {
                release("unregister the floating Dock profile observer") {
                    application.contentResolver.unregisterContentObserver(pointer)
                }
            }
            if (attemptedEvents) {
                release("unregister the floating Dock receiver") { application.unregisterReceiver(events) }
            }
            release("unregister the floating Dock lifecycle callbacks") {
                application.unregisterActivityLifecycleCallbacks(activities)
            }
        }
    }

    private suspend fun registerObserver(source: String, register: () -> Unit) {
        registerFloatingDockObserver(register) { Log.w(TAG, "Could not observe $source for floating Dock", it) }
    }

    private fun canShow(): Boolean = try {
        watching && visibleDock == null &&
            application.getSystemService(PowerManager::class.java)?.isInteractive == true &&
            UnlockState.isScreenUnlocked(application) &&
            authority.primaryAllowed() &&
            canDrawDockOverlay(application)
    } catch (failure: RuntimeException) {
        Log.w(TAG, "Could not check floating Dock access", failure)
        false
    }

    private fun refresh() {
        if (!canShow()) {
            detach()
        } else if (attached == null) {
            attach()
        }
    }

    @SuppressLint("RtlHardcoded")
    private fun attach() {
        try {
            val display = application.getSystemService(DisplayManager::class.java)
                ?.getDisplay(Display.DEFAULT_DISPLAY) ?: return
            val displayContext = application.createDisplayContext(display)
            val context = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                displayContext.createWindowContext(WINDOW_TYPE, null)
            } else {
                displayContext
            }
            val windows = context.getSystemService(WindowManager::class.java) ?: return
            val size = (BUTTON_SIZE_DP * context.resources.displayMetrics.density).roundToInt()
            val margin = (EDGE_MARGIN_DP * context.resources.displayMetrics.density).roundToInt()
            val space = availableSpace(windows)
            val maxX = (space.x - size).coerceAtLeast(0)
            val maxY = (space.y - size).coerceAtLeast(0)
            val params = WindowManager.LayoutParams(
                size, size, WINDOW_TYPE, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.LEFT
                x = (position?.x ?: maxX - margin).coerceIn(0, maxX)
                y = (position?.y ?: maxY / 2).coerceIn(0, maxY)
                title = context.getString(R.string.dock_label)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    setFitInsetsTypes(safeInsets())
                    setFitInsetsIgnoringVisibility(true)
                }
            }
            val button = DockButton(context, params) { x, y ->
                moveTo(x.coerceIn(0, maxX), y.coerceIn(0, maxY))
            }.apply {
                setOnClickListener {
                    if (attached?.view === this) openDock()
                }
            }
            windows.addView(button, params)
            attached = AttachedButton(button, params, windows)
        } catch (failure: RuntimeException) {
            Log.w(TAG, "Could not attach the floating Dock button", failure)
        }
    }

    private fun moveTo(x: Int, y: Int) {
        val button = attached ?: return
        val params = button.params
        if (params.x == x && params.y == y) return
        params.x = x
        params.y = y
        try {
            button.windows.updateViewLayout(button.view, params)
            position = Point(x, y)
        } catch (failure: RuntimeException) {
            Log.w(TAG, "Could not move the floating Dock button", failure)
            detach()
        }
    }

    private fun openDock() {
        if (!canShow()) {
            detach()
            return
        }
        try {
            application.startActivity(
                Intent(application, DockActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } catch (failure: RuntimeException) {
            Log.w(TAG, "Could not open Dock from the floating button", failure)
        }
    }

    private fun detach() {
        val button = attached ?: return
        attached = null
        release("hide the floating Dock button") { button.view.visibility = View.INVISIBLE }
        release("remove the floating Dock window") { button.windows.removeViewImmediate(button.view) }
    }

    private inline fun release(operation: String, action: () -> Unit) {
        try {
            action()
        } catch (failure: RuntimeException) {
            Log.w(TAG, "Could not $operation", failure)
        }
    }

    @Suppress("DEPRECATION")
    private fun availableSpace(windows: WindowManager): Point {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return Point().also { windows.defaultDisplay.getSize(it) }
        }
        val metrics = windows.currentWindowMetrics
        val insets = metrics.windowInsets.getInsetsIgnoringVisibility(safeInsets())
        return Point(
            metrics.bounds.width() - insets.left - insets.right,
            metrics.bounds.height() - insets.top - insets.bottom,
        )
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
    private fun safeInsets(): Int = WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()

    private data class AttachedButton(
        val view: DockButton,
        val params: WindowManager.LayoutParams,
        val windows: WindowManager,
    )
}

private class DockButton(
    context: Context,
    private val windowParams: WindowManager.LayoutParams,
    private val moveTo: (Int, Int) -> Unit,
) : Button(context) {
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var originX = 0f
    private var originY = 0f
    private var windowX = 0
    private var windowY = 0
    private var tracking = false
    private var dragging = false

    init {
        setText(R.string.floating_dock_button)
        contentDescription = context.getString(R.string.dock_label)
        setTextColor(Color.WHITE)
        textSize = 12f
        setAllCaps(false)
        gravity = Gravity.CENTER
        setPadding(0, 0, 0, 0)
        stateListAnimator = null
        background = RippleDrawable(
            ColorStateList.valueOf(0x40ffffff),
            GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xe6253045.toInt())
            },
            null,
        )
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                originX = event.rawX
                originY = event.rawY
                windowX = windowParams.x
                windowY = windowParams.y
                tracking = true
                dragging = false
                isPressed = true
            }
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                if (!tracking) return true
                val dx = event.rawX - originX
                val dy = event.rawY - originY
                if (!dragging && dx * dx + dy * dy > touchSlop * touchSlop) {
                    dragging = true
                    isPressed = false
                }
                if (dragging) moveTo(windowX + dx.roundToInt(), windowY + dy.roundToInt())
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    tracking = false
                    isPressed = false
                    if (!dragging) performClick()
                }
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                tracking = false
                isPressed = false
            }
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()
}
