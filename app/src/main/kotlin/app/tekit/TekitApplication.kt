package app.tekit

import android.app.Application
import app.tekit.dock.DockController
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
 * unlock. Log items live in shared storage and are created after unlock. Background
 * bring-up (the VPN and the daemon activation) is armed here through [StartupCoordinator];
 * [MainActivity] drives the interactive activation.
 */
class TekitApplication : Application() {
    lateinit var runtime: ProductRuntime
        private set

    override fun onCreate() {
        super.onCreate()
        if (Application.getProcessName() != packageName) return
        val deviceProtected = createDeviceProtectedStorageContext()
        val files = deviceProtected.filesDir
        runtime = ProductRuntime(
            store = AppStateStore(File(files, "app-state.json")),
            appContext = deviceProtected,
            logRoot = File(DaemonCommand.SCRIPT_DIR, "logs"),
            // Credential-encrypted storage, resolved only after the first unlock.
            privateLogRoot = { File(filesDir, "logs") },
        )
        runtime.start()
        // Boot, the accessibility service and an explicit Activity start all create this process;
        // the coordinator waits for the unlock itself and is idempotent across those entry points.
        StartupCoordinator.start(this, runtime)
        // The dock is process state: arming it here loads the grid, icons and history before the
        // first opening, and child processes return above.
        DockController.start(this, runtime)
    }
}
