package app.tekit.daemon

import android.app.ActivityManager
import android.app.IActivityManager
import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.os.ServiceManager
import android.util.Log
import app.tekit.protocol.DaemonState
import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.describe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.lang.reflect.InvocationTargetException

/** Keeps Main's foreground RuntimeService running while hydration permits it. */
internal class MainRecovery(private val runtime: DaemonRuntime) {
    private val component = ComponentName(Endpoints.APP_PACKAGE, "${Endpoints.APP_PACKAGE}.RuntimeService")
    private val activities by lazy {
        checkNotNull(runtime.system.getSystemService(ActivityManager::class.java))
    }

    private var monitor: Job? = null

    fun start() {
        monitor = runtime.scope.launch {
            while (isActive) {
                try {
                    val uid = visibleMainUid()
                    if (uid != null && !serviceIsForeground(uid)) {
                        restoreRuntimeService(uid)
                    }
                } catch (failure: Exception) {
                    if (failure is CancellationException) throw failure
                    if (isActive) Log.w(TAG, "Main recovery check failed: ${failure.describe()}")
                }
                delay(CHECK_INTERVAL_MS)
            }
        }
    }

    fun close() {
        monitor?.cancel()
    }

    private fun visibleMainUid(): Int? {
        if (runtime.lifecycle.state == DaemonState.STOPPING || !runtime.hydration.allowsMainRecovery()) return null
        val packages = runtime.hydrationPackages() ?: return null
        if (packages.isApplicationHidden(Endpoints.APP_PACKAGE)) return null
        return try {
            packages.getPackageUid(Endpoints.APP_PACKAGE)
        } catch (failure: RpcException) {
            if (failure.code == ErrorCode.NOT_FOUND) null else throw failure
        }
    }

    @Suppress("DEPRECATION") // The daemon queries services under the system UID.
    private fun serviceIsForeground(uid: Int): Boolean {
        val services = checkNotNull(activities.getRunningServices(Int.MAX_VALUE)) {
            "ActivityManager returned no service list"
        }
        return services.any {
            it.uid == uid && it.service == component && it.pid > 0 && it.foreground
        }
    }

    private fun restoreRuntimeService(uid: Int) {
        runtime.lifecycle.exclusive("restore Main's foreground service", EXCLUSIVE_WAIT_MS).use {
            if (visibleMainUid() != uid || serviceIsForeground(uid)) return
            startRuntimeService()
            Log.i(TAG, "requested Main's RuntimeService")
        }
    }

    private fun startRuntimeService() {
        val manager = IActivityManager.Stub.asInterface(ServiceManager.getService("activity"))
            ?: error("the activity manager is unavailable")
        val intent = Intent().setComponent(component).addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
        val hasCallingFeatureId = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        val parameterCount = if (hasCallingFeatureId) 7 else 6
        val start = IActivityManager::class.java.methods.single {
            it.name == "startService" && it.parameterTypes.size == parameterCount
        }
        val started = try {
            if (hasCallingFeatureId) {
                start.invoke(manager, null, intent, null, true, "android", null, Endpoints.USER_ID)
            } else {
                start.invoke(manager, null, intent, null, true, "android", Endpoints.USER_ID)
            }
        } catch (failure: InvocationTargetException) {
            throw failure.targetException
        }
        check(started == component) { "ActivityManager returned $started for $component" }
    }

    private companion object {
        const val TAG = "tekit-daemon-main-recovery"
        const val CHECK_INTERVAL_MS = 5_000L
        const val EXCLUSIVE_WAIT_MS = 10_000L
    }
}
