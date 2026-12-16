package app.tekit

import android.app.Application
import android.os.UserManager
import android.util.Log
import app.tekit.protocol.describe
import app.tekit.state.AppStateStore
import java.io.File

/**
 * Process-level entry of the App.
 *
 * Only the main process owns product state. Child processes (for example a future WebView process)
 * get an Application instance too; loading or writing `app-state.json` there would race the owner,
 * so [runtime] stays uninitialized outside `app.tekit`.
 *
 * State lives in device-protected storage because the daemon must be usable before the first
 * unlock. The log buffer lives in shared storage and is opened after unlock. The Companion's VPN
 * startup watch is armed here through [StartupCoordinator] according to the resolved role.
 *
 * [role] is resolved from the process user and the public profile list before any product runtime
 * exists.
 */
class TekitApplication : Application() {
    lateinit var runtime: ProductRuntime
        private set

    /** The runtime role of this process; derived, never persisted. */
    lateinit var role: RuntimeRole
        private set

    override fun onCreate() {
        super.onCreate()
        if (Application.getProcessName() != packageName) return
        val deviceProtected = createDeviceProtectedStorageContext()
        StaleCaches.start(this, deviceProtected)
        val files = deviceProtected.filesDir
        role = RoleResolver.resolve(
            currentUserId = currentUserId(),
            profileCount = profileCount(),
        )
        runtime = ProductRuntime(
            store = AppStateStore(File(files, "app-state.json")),
            appContext = deviceProtected,
            logBufferFile = File(DaemonCommand.LOG_BUFFER_PATH),
            role = role,
        )
        runtime.start()
        // Boot, the accessibility service and an explicit Activity start all create this process;
        // the coordinator waits for the unlock itself, is idempotent across those entry points and
        // applies the same role gate.
        StartupCoordinator.start(this, runtime)
    }

    /** Reads the public profile list; a failed query is null, which resolves to Primary off user 0. */
    private fun profileCount(): Int? =
        try {
            getSystemService(UserManager::class.java)?.getUserProfiles()?.size
        } catch (failure: RuntimeException) {
            Log.w(TAG, "could not read the user profiles: ${failure.describe()}", failure)
            null
        }

    private companion object {
        const val TAG = "TekitApplication"
    }
}
