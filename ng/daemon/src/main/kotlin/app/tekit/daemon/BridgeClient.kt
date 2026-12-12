package app.tekit.daemon

import android.content.pm.IPackageInstaller
import android.content.pm.IPackageManager
import android.os.Bundle
import android.os.IBinder
import android.util.Log
import app.tekit.daemon.core.ProviderClient

/**
 * The daemon cannot bind an App service, so the App exports a provider and the daemon calls
 * attach() on it. The daemon sends its own binder; the App sends back the PackageManager and
 * PackageInstaller binders it alone can reach.
 */
internal class BridgeClient(private val server: DaemonServer) {
    @Volatile
    private var running = true

    @Synchronized
    fun start() {
        Thread({
            while (running) {
                if (attach()) return@Thread
                try {
                    Thread.sleep(RETRY_MS)
                } catch (failure: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return@Thread
                }
            }
        }, "daemon-bridge").start()
    }

    private fun attach(): Boolean {
        val handle = try {
            ProviderClient.open(AUTHORITY)
        } catch (failure: Throwable) {
            Log.w(TAG, "App bridge is not ready: ${failure.message ?: failure.javaClass.simpleName}")
            return false
        }
        return try {
            val extras = Bundle().apply { putBinder("daemon", server.binder) }
            val reply = ProviderClient.call(handle.provider, AUTHORITY, "attach", null, extras)
            val packageManagerBinder = reply?.getBinder("packageManager")
            val packageInstallerBinder = reply?.getBinder("packageInstaller")
            if (packageManagerBinder == null || packageInstallerBinder == null) {
                Log.w(TAG, "App bridge did not return both system binders")
                handle.close()
                false
            } else {
                server.onBridge(
                    IPackageManager.Stub.asInterface(packageManagerBinder),
                    IPackageInstaller.Stub.asInterface(packageInstallerBinder),
                )
                linkDeath(handle)
                Log.i(TAG, "attached to the App bridge")
                true
            }
        } catch (failure: Throwable) {
            Log.w(TAG, "attach failed: ${failure.message ?: failure.javaClass.simpleName}")
            handle.close()
            false
        }
    }

    private fun linkDeath(handle: ProviderClient.ProviderHandle) {
        try {
            handle.provider.asBinder().linkToDeath({
                Log.w(TAG, "App bridge died; reconnecting")
                handle.close()
                if (running) start()
            }, 0)
        } catch (failure: Throwable) {
            Log.w(TAG, "could not watch the App bridge", failure)
            handle.close()
        }
    }

    private companion object {
        const val TAG = "tekit-daemon-bridge"
        const val AUTHORITY = "app.tekit.bridge"
        const val RETRY_MS = 500L
    }
}
