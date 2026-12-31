package app.tekit.daemon

import android.app.IActivityManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.ServiceManager
import android.util.Log
import app.tekit.protocol.DaemonState
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.atomic.AtomicReference

/** Restores Main after a correlated OEM memory or launcher cleanup stop on the C8. */
internal class SprdMainRecovery(private val runtime: DaemonRuntime) {
    private val reader = AtomicReference<Process?>()
    private val latestStop = AtomicReference<MainMemoryStop.Stop?>()

    @Volatile
    private var closed = false
    private var collector: Job? = null

    fun start() {
        if (Build.VERSION.SDK_INT != Build.VERSION_CODES.P ||
            Build.MODEL != "CB-C8-STU" || Build.HARDWARE != "ud710_21c10"
        ) return
        collector = runtime.scope.launch {
            while (isActive) {
                try {
                    collect()
                } catch (failure: Exception) {
                    if (failure is CancellationException) throw failure
                    if (isActive) Log.w(TAG, "OEM stop observation failed: ${failure.describe()}")
                } finally {
                    latestStop.set(null)
                }
                delay(RECONNECT_MS)
            }
        }
    }

    fun close() {
        closed = true
        latestStop.set(null)
        collector?.cancel()
        reader.getAndSet(null)?.destroy()
    }

    private fun collect() {
        val matcher = MainMemoryStop(System.currentTimeMillis())
        val logcat = ProcessBuilder(
            "/system/bin/logcat", "-b", "main", "-b", "system",
            "-v", "threadtime,uid,epoch,usec", "-T", "1", "-s",
            "lowmemorykiller", "lmkd", "ActivityManager", "Iflytek_lzchen3",
        ).redirectErrorStream(true).start()
        reader.set(logcat)
        try {
            if (closed) return
            logcat.inputStream.bufferedReader().useLines { lines ->
                for (line in lines) {
                    if (closed) return@useLines
                    val stop = matcher.accept(line) ?: continue
                    latestStop.set(stop)
                    if (stop.cause != null) {
                        runtime.scope.launch {
                            delay(SETTLE_MS)
                            recover(stop)
                        }
                    }
                }
            }
        } finally {
            reader.compareAndSet(logcat, null)
            logcat.destroy()
        }
    }

    private suspend fun recover(stop: MainMemoryStop.Stop) {
        if (System.currentTimeMillis() - stop.timestampMs !in 0..MAX_EVENT_AGE_MS || !eligible(stop)) return
        try {
            val manager = IActivityManager.Stub.asInterface(ServiceManager.getService("activity"))
                ?: error("the activity manager is unavailable")
            runtime.lifecycle.exclusive("recover OEM stop", EXCLUSIVE_WAIT_MS).use {
                if (!eligible(stop)) return
                val packages = runtime.hydrationPackages() ?: return
                val main = packages.getPackageInfo(Endpoints.APP_PACKAGE).applicationInfo ?: return
                if (main.uid != stop.appUid || packages.isApplicationHidden(Endpoints.APP_PACKAGE)) return
                if (stop.cause == MainMemoryStop.Cause.LAUNCHER_CLEANUP) {
                    val launcher = packages.getPackageInfo(OEM_LAUNCHER).applicationInfo ?: return
                    if (launcher.uid != stop.launcherUid || launcher.flags and ApplicationInfo.FLAG_SYSTEM == 0) return
                }
                if (!eligible(stop)) return
                if (main.flags and ApplicationInfo.FLAG_STOPPED == 0 && mainIsRunning(manager, stop.appUid)) {
                    runtime.bridge.reattach()
                    return
                }
                try {
                    startRuntimeService(manager)
                    Log.i(TAG, "requested Main's RuntimeService after ${stop.cause}")
                } catch (failure: Exception) {
                    if (failure is CancellationException) throw failure
                    Log.w(TAG, "could not start Main's RuntimeService: ${failure.describe()}")
                }
                runtime.bridge.reattach()
            }

            delay(SERVICE_START_GRACE_MS)
            if (!eligible(stop) || mainIsRunning(manager, stop.appUid)) return
            runtime.lifecycle.exclusive("launch Main after OEM stop", EXCLUSIVE_WAIT_MS).use {
                if (!eligible(stop) || mainIsRunning(manager, stop.appUid)) return
                val packages = runtime.hydrationPackages() ?: return
                if (packages.isApplicationHidden(Endpoints.APP_PACKAGE) || !eligible(stop)) return
                runtime.hydration.launchMainAnchor()
                Log.i(TAG, "requested Main's hydration activity after ${stop.cause}")
                runtime.bridge.reattach()
            }
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            Log.w(TAG, "could not recover Main after ${stop.cause}: ${failure.describe()}")
        }
    }

    private fun eligible(stop: MainMemoryStop.Stop): Boolean =
        !closed && latestStop.get() === stop &&
            runtime.lifecycle.state != DaemonState.STOPPING && runtime.hydration.allowsMainRecovery()

    private fun mainIsRunning(manager: IActivityManager, uid: Int): Boolean =
        manager.runningAppProcesses.orEmpty().any { it.uid == uid && it.processName == Endpoints.APP_PACKAGE }

    private fun startRuntimeService(manager: IActivityManager) {
        val component = ComponentName(Endpoints.APP_PACKAGE, "${Endpoints.APP_PACKAGE}.RuntimeService")
        val intent = Intent().setComponent(component).addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
        val start = IActivityManager::class.java.methods.single {
            it.name == "startService" && it.parameterTypes.size == 6
        }
        val started = try {
            start.invoke(manager, null, intent, null, true, "android", Endpoints.USER_ID)
        } catch (failure: InvocationTargetException) {
            throw failure.targetException
        }
        check(started == component) { "ActivityManager returned $started for $component" }
    }

    private companion object {
        const val TAG = "tekit-daemon-main-recovery"
        const val OEM_LAUNCHER = "com.android.iflylauncher3"
        const val SETTLE_MS = 200L
        const val EXCLUSIVE_WAIT_MS = 10_000L
        const val SERVICE_START_GRACE_MS = 1_200L
        const val MAX_EVENT_AGE_MS = 1_500L
        const val RECONNECT_MS = 2_000L
    }
}
