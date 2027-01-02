package app.tekit

import android.app.Application
import android.util.Log
import app.tekit.client.DaemonCommand
import app.tekit.dock.DockController
import app.tekit.focus.FocusStore
import app.tekit.focus.FocusSiteStore
import app.tekit.state.AppStateStore
import app.tekit.ui.TailscaleLoginNotifications
import java.io.File

/**
 * Process-level entry of the App.
 *
 * Only the main process owns product state. Child processes (for example a future WebView process)
 * get an Application instance too; loading or writing `app-state.json` there would race the owner,
 * so [runtime] stays uninitialized outside `app.tekit`.
 *
 * State lives in device-protected storage because the daemon must be usable before the first
 * unlock. The log buffer lives in shared storage and is opened after unlock. Background
 * bring-up (the VPN and the daemon activation) is armed here through [StartupCoordinator];
 * [SettingsActivity] drives the interactive activation.
 */
class TekitApplication : Application() {
    internal val focus by lazy { FocusStore(this) }
    internal val focusSites by lazy { FocusSiteStore(this) }

    lateinit var runtime: ProductRuntime
        private set

    override fun onCreate() {
        super.onCreate()
        if (Application.getProcessName() != packageName) return
        // Companion is an AppRole, not a second product runtime. Its daemon bridge is independent
        // of Application, so it must not construct ProductRuntime or start any Main tracks.
        if (!AppIdentity.isMain(this)) return
        val deviceProtected = createDeviceProtectedStorageContext()
        val files = deviceProtected.filesDir
        runtime = ProductRuntime(
            store = AppStateStore(
                file = File(files, "app-state.json"),
                onQuarantined = { backup, version ->
                    val record = version?.let { "state version $it" } ?: "state with unreadable version"
                    Log.w("TekitState", "could not load $record; saved it as $backup and loaded defaults")
                },
            ),
            appContext = deviceProtected,
            logBufferFile = File(DaemonCommand.SCRIPT_DIR, "logbuffer"),
        )
        runtime.start()
        TailscaleLoginNotifications.start(this)
        // Boot, the bridge provider, the accessibility service and Activities can create this
        // process. The coordinator waits for the unlock itself.
        StartupCoordinator.start(this, runtime)
        // The dock is process state: arming it here loads the grid, icons and history before the
        // first opening, and child processes return above.
        DockController.start(this, runtime)
    }
}
