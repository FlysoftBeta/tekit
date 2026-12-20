package app.tekit.companion

import android.app.Application
import app.tekit.MainProcessRuntime
import app.tekit.RuntimeRole
import app.tekit.companion.activation.ActivationController
import app.tekit.sharing.primaryPreferenceSync
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Starts Companion services and forwards Dock requests to Primary. */
internal class CompanionRuntime(private val application: Application) : MainProcessRuntime {
    override val role: RuntimeRole get() = RuntimeRole.COMPANION

    override fun start() {
        ActivationController.start(application)
        CompanionVpnStartup.start(application)
    }

    suspend fun openPrimaryDock() {
        val connection = primaryPreferenceSync.liveConnection() ?: return
        withContext(Dispatchers.IO) { connection.openDock() }
    }
}
