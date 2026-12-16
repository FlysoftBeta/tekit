package app.tekit

import android.app.Application
import android.os.UserManager
import android.util.Log
import app.tekit.dock.DockController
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
 * unlock. The log buffer lives in shared storage and is opened after unlock. Background
 * bring-up (the VPN and the daemon activation) is armed here through [StartupCoordinator] according
 * to the resolved role; [SettingsActivity] drives the interactive activation.
 *
 * Phase 3B resolves [role] before any product runtime exists. The profile journal is loaded from a
 * separate device-protected file; the role is derived from the process user, the journal phase and
 * the public profile list. Only the Console starts the dock or arms daemon activation.
 */
class TekitApplication : Application() {
    lateinit var runtime: ProductRuntime
        private set

    /** The runtime role of this process; derived, never persisted. */
    lateinit var role: RuntimeRole
        private set

    /** Owns the migration recovery journal for later onboarding. */
    lateinit var journalStore: ProfileJournalStore
        private set

    override fun onCreate() {
        super.onCreate()
        if (Application.getProcessName() != packageName) return
        val deviceProtected = createDeviceProtectedStorageContext()
        StaleCaches.start(this, deviceProtected)
        val files = deviceProtected.filesDir
        journalStore = ProfileJournalStore(File(files, PROFILE_JOURNAL_FILE))
        val journal = journalStore.load()
        role = RoleResolver.resolve(
            currentUserId = currentUserId(),
            phase = journal.phase,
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
        // The dock is process state: arming it here loads the grid, icons and history before the
        // first opening, and child processes return above. Only the Console owns it.
        if (role == RuntimeRole.CONSOLE) {
            DockController.start(this, runtime)
        }
    }

    /** Reads the public profile list; a failed query is null so the resolver keeps Console behavior. */
    private fun profileCount(): Int? =
        try {
            getSystemService(UserManager::class.java)?.getUserProfiles()?.size
        } catch (failure: RuntimeException) {
            Log.w(TAG, "could not read the user profiles: ${failure.describe()}", failure)
            null
        }

    private companion object {
        const val TAG = "TekitApplication"
        const val PROFILE_JOURNAL_FILE = "profile-journal.json"
    }
}
