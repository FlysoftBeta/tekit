package app.tekit.daemon

import android.os.SystemClock
import android.util.Log
import app.tekit.protocol.DaemonState
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.ForegroundSwitchesParams
import app.tekit.protocol.HydrationState
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive

/** Force-stops the OEM Home and login packages once per Home absence for the tablet user. */
internal class LauncherCleanup(private val runtime: DaemonRuntime) {
    private class Enabled

    private val enabled = MutableStateFlow<Enabled?>(null)

    fun setEnabled(value: Boolean) {
        enabled.update { current -> if (value) current ?: Enabled() else null }
    }

    suspend fun run() {
        enabled.collectLatest { setting ->
            if (setting != null) monitor(setting)
        }
    }

    private suspend fun monitor(setting: Enabled) {
        val timer = LauncherAwayTimer()
        var peer: AppSession? = null
        var hasLauncher = false
        var previousWall: Long? = null
        var previousElapsed = 0L
        while (currentCoroutineContext().isActive) {
            try {
                val session = runtime.session.takeIf { runtime.hydration.state == HydrationState.HYDRATED }
                if (session !== peer) {
                    timer.reset()
                    previousWall = null
                    hasLauncher = session != null && isLauncherInstalled()
                    peer = session
                }
                if (session != null && hasLauncher) {
                    val elapsed = SystemClock.elapsedRealtime()
                    val wall = System.currentTimeMillis()
                    val since = previousWall
                    val clockStable = since != null &&
                        abs((wall - since) - (elapsed - previousElapsed)) < CLOCK_TOLERANCE_MS
                    if (!clockStable) timer.invalidateObservation()
                    // Usage events cover Home visits that begin and end between task snapshots.
                    val switches = if (since != null && clockStable) {
                        ForegroundUsage.switches(session.usageStatsManager, ForegroundSwitchesParams(since, emptyList()))
                    } else {
                        null
                    }
                    previousElapsed = elapsed
                    previousWall = switches?.until ?: wall
                    val visitedHome =
                        switches?.switches?.any { it.packageName == Endpoints.IFly_LAUNCHER_PACKAGE } == true
                    val visible = runtime.tasks.visibleTopPackages()
                    if (visible.isEmpty()) {
                        timer.invalidateObservation()
                    } else {
                        val cleanupDue = timer.isDue(
                            elapsed,
                            launcherSeen = visitedHome || Endpoints.IFly_LAUNCHER_PACKAGE in visible,
                            loginVisible = Endpoints.IFly_LOGIN_PACKAGE in visible,
                        )
                        if (cleanupDue) stopIfStillAway(setting, session, timer)
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                timer.invalidateObservation()
                previousWall = null
                Log.w(TAG, "could not check launcher activity: ${failure.describe()}")
            }
            delay(POLL_MS)
        }
    }

    private fun isLauncherInstalled(): Boolean = try {
        runtime.packages?.getPackageUid(Endpoints.IFly_LAUNCHER_PACKAGE) != null
    } catch (failure: RpcException) {
        if (failure.code != ErrorCode.NOT_FOUND) throw failure
        false
    }

    private suspend fun stopIfStillAway(setting: Enabled, session: AppSession, timer: LauncherAwayTimer) {
        if (runtime.lifecycle.state != DaemonState.SERVING) return
        val gate = try {
            runtime.lifecycle.exclusive("stop background launcher and login", 0)
        } catch (failure: RpcException) {
            if (failure.code != ErrorCode.UNAVAILABLE) throw failure
            return
        }
        gate.use {
            val visible = runtime.tasks.visibleTopPackages()
            if (visible.isEmpty()) {
                timer.invalidateObservation()
                return
            }
            if (Endpoints.IFly_LAUNCHER_PACKAGE in visible) {
                timer.reset()
                return
            }
            if (Endpoints.IFly_LOGIN_PACKAGE in visible) return
            val manager = runtime.tasks.activityManager()
            for (packageName in PACKAGES) {
                currentCoroutineContext().ensureActive()
                if (enabled.value !== setting || runtime.session !== session ||
                    runtime.hydration.state != HydrationState.HYDRATED || runtime.lifecycle.state == DaemonState.STOPPING
                ) return
                timer.markAttempted()
                try {
                    runtime.tasks.call("force-stop $packageName") {
                        manager.forceStopPackage(packageName, Endpoints.USER_ID)
                    }
                    Log.i(TAG, "force-stopped $packageName")
                } catch (failure: RpcException) {
                    Log.w(TAG, "could not force-stop $packageName: ${failure.describe()}")
                }
            }
        }
    }

    private companion object {
        const val TAG = "tekit-launcher-cleanup"
        const val POLL_MS = 2_000L
        const val CLOCK_TOLERANCE_MS = 2_000L
        val PACKAGES = listOf(Endpoints.IFly_LAUNCHER_PACKAGE, Endpoints.IFly_LOGIN_PACKAGE)
    }
}

internal class LauncherAwayTimer {
    private var awaySince: Long? = null
    private var attempted = false

    fun reset() {
        invalidateObservation()
        attempted = false
    }

    fun invalidateObservation() {
        awaySince = null
    }

    fun isDue(now: Long, launcherSeen: Boolean, loginVisible: Boolean): Boolean {
        if (launcherSeen) {
            reset()
            return false
        }
        val since = awaySince ?: now.also { awaySince = it }
        return !attempted && !loginVisible && now - since >= AWAY_MS
    }

    fun markAttempted() {
        attempted = true
    }

    private companion object {
        const val AWAY_MS = 60_000L
    }
}
