package app.tekit.adb

import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import android.os.ServiceManager
import android.os.UserHandle
import android.os.UserManager
import app.tekit.protocol.Endpoints
import app.tekit.protocol.describe
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

private const val DEPLOYMENT_WAKE_LOCK_TIMEOUT_MS = 180_000L

internal fun requireMainUserUnlocked(context: Context) {
    val foregroundUser = queryUnlockState("the foreground user") {
        ActivityManager::class.java.getMethod("getCurrentUser").invoke(null) as Int
    }
    verifyMainUserUnlocked(
        foregroundUser,
        userUnlocked = {
            queryUnlockState("Main User ${Endpoints.USER_ID}'s unlock state") {
                val manager = checkNotNull(context.getSystemService(UserManager::class.java))
                val mainUser = UserHandle.getUserHandleForUid(Endpoints.USER_ID * Endpoints.USER_ID_RANGE)
                manager.isUserRunning(mainUser) && manager.isUserUnlocked(mainUser)
            }
        },
        keyguardLocked = {
            queryUnlockState("the lock screen state") {
                val binder = checkNotNull(ServiceManager.getService(Context.WINDOW_SERVICE))
                val stub = Class.forName("android.view.IWindowManager\$Stub")
                val manager = checkNotNull(stub.getMethod("asInterface", IBinder::class.java).invoke(null, binder))
                // Read the window service result with IPC failures propagated to the caller.
                Class.forName("android.view.IWindowManager").getMethod("isKeyguardLocked")
                    .invoke(manager) as Boolean
            }
        },
    )
}

internal fun verifyMainUserUnlocked(
    foregroundUser: Int,
    userUnlocked: () -> Boolean,
    keyguardLocked: () -> Boolean,
) {
    if (foregroundUser != Endpoints.USER_ID) {
        throw BootstrapFailure(
            "The foreground user is $foregroundUser. Switch to Main User ${Endpoints.USER_ID} and unlock it.",
        )
    }
    if (!userUnlocked() || keyguardLocked()) {
        throw BootstrapFailure("Unlock Main User ${Endpoints.USER_ID} and dismiss the lock screen before Bootstrap.")
    }
}

private inline fun <T> queryUnlockState(subject: String, read: () -> T): T = try {
    read()
} catch (failure: InvocationTargetException) {
    throw BootstrapFailure("Could not confirm $subject: ${failure.targetException.describe()}", failure.targetException)
} catch (failure: Exception) {
    throw BootstrapFailure("Could not confirm $subject: ${failure.describe()}", failure)
} catch (failure: LinkageError) {
    throw BootstrapFailure("Could not confirm $subject: ${failure.describe()}", failure)
}

internal fun <T> holdDeploymentWakeLock(
    context: Context,
    warn: (String) -> Unit,
    deploy: (requireWakeLock: () -> Unit) -> T,
): T {
    val lock = try {
        if (context.checkPermission(Manifest.permission.WAKE_LOCK, Process.myPid(), Process.myUid()) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            throw SecurityException("the calling UID lacks WAKE_LOCK")
        }
        val power = checkNotNull(context.getSystemService(PowerManager::class.java)) { "power service unavailable" }
        power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tekit:primary-deployment").apply {
            setReferenceCounted(false)
            acquire(DEPLOYMENT_WAKE_LOCK_TIMEOUT_MS)
        }
    } catch (failure: RuntimeException) {
        throw BootstrapFailure("Could not acquire the deployment WakeLock (${failure.describe()})", failure)
    }
    return deployWithWakeLock(
        DEPLOYMENT_WAKE_LOCK_TIMEOUT_MS,
        isHeld = { lock.isHeld },
        release = {
            try {
                lock.release()
            } catch (failure: RuntimeException) {
                warn("Could not release the deployment WakeLock (${failure.describe()})")
            }
        },
        deploy = deploy,
    )
}

internal fun <T> deployWithWakeLock(
    timeoutMs: Long,
    isHeld: () -> Boolean,
    release: () -> Unit,
    deploy: (requireWakeLock: () -> Unit) -> T,
): T {
    // PowerManager schedules its timeout on an ActivityThread handler. app_process does not run
    // the main looper, so a worker also bounds the lock while synchronous deployment is blocked.
    val guard = Any()
    var released = false
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
    fun requireHeld() {
        synchronized(guard) {
            if (released || System.nanoTime() - deadline >= 0) {
                throw BootstrapFailure("The deployment WakeLock expired after $timeoutMs ms")
            }
            val held = try {
                isHeld()
            } catch (failure: RuntimeException) {
                throw BootstrapFailure(
                    "Could not confirm the deployment WakeLock is held (${failure.describe()})", failure,
                )
            }
            if (!held) throw BootstrapFailure("The deployment WakeLock is no longer held")
        }
    }
    fun releaseOnce() {
        synchronized(guard) {
            if (released) return
            released = true
            release()
        }
    }
    val timeoutWorker = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "tekit-adb-wake-lock").apply { isDaemon = true }
    }
    try {
        timeoutWorker.schedule(Runnable(::releaseOnce), timeoutMs, TimeUnit.MILLISECONDS)
        requireHeld()
        return deploy(::requireHeld).also { requireHeld() }
    } finally {
        releaseOnce()
        timeoutWorker.shutdownNow()
    }
}
