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
 * unlock. Log items live in credential-encrypted storage and are created after unlock. There is no
 * background activation loop: [MainActivity] drives activation.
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
            // Credential-encrypted storage, resolved only after the first unlock.
            logRoot = { File(filesDir, "logs") },
        )
        runtime.start()
        // The dock is process state: arming it here loads the grid, icons and history before the
        // first opening, and child processes return above.
        DockController.start(this, runtime)
    }
}
