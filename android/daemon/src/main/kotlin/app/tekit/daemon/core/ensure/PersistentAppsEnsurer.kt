package app.tekit.daemon.core.ensure

import app.tekit.daemon.core.SystemContext
import app.tekit.protocol.DevicePolicy
import app.tekit.protocol.Endpoints

/**
 * Keeps tekit and [DevicePolicy.alwaysRunApps] in the OEM persistent-app list. It does not wait for
 * the App's policy: tekit is listed from the first pass.
 */
internal class PersistentAppsEnsurer(private val system: SystemContext) : Ensurer {
    override val id = "persistent-apps"

    override suspend fun apply(desired: DevicePolicy) {
        system.ensurePersistentApps(packages(desired))
    }

    override suspend fun restore(desired: DevicePolicy) {
        system.removePersistentApps(packages(desired))
    }

    private fun packages(desired: DevicePolicy): List<String> = listOf(Endpoints.APP_PACKAGE) + desired.alwaysRunApps
}
