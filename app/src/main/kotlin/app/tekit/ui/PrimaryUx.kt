package app.tekit.ui

import android.content.Intent
import app.tekit.DockActivity
import app.tekit.TekitApplication
import app.tekit.dock.DockController
import app.tekit.dock.FloatingDock
import app.tekit.dock.files.DockDocumentsProvider
import app.tekit.primary.PrimaryRuntime
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** Starts the Primary process's Dock surfaces and opens Dock on request. */
internal class PrimaryUx(
    private val application: TekitApplication,
    private val primary: PrimaryRuntime,
) {
    fun startDock() {
        application.managementChanges.observe { DockDocumentsProvider.notifyRootsChanged(application) }
        DockDocumentsProvider.notifyRootsChanged(application)
        DockController.start(
            application = application,
            taskSessions = primary.dockTaskSessions,
            readyTasks = primary::readyDockTasks,
            allowBluetooth = primary.snapshotFlow.map { it.state.config.allowBluetooth }.distinctUntilChanged(),
        )
    }

    fun startFloatingDock() {
        FloatingDock.start(application, primary.snapshotFlow.map { it.state.dockOpenMode })
    }

    fun launchAssistDock() {
        application.startActivity(
            Intent(application, DockActivity::class.java)
                .setAction(Intent.ACTION_ASSIST)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }
}
