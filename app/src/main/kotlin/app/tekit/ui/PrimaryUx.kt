package app.tekit.ui

import app.tekit.TekitApplication
import app.tekit.dock.DockController
import app.tekit.dock.FloatingDock
import app.tekit.dock.files.DockDocumentsProvider
import app.tekit.primary.PrimaryRuntime
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** Starts the Primary process's Dock surfaces. */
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
}
