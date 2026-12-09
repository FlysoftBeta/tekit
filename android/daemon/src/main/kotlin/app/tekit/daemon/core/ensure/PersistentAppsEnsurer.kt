package app.tekit.daemon.core.ensure

import app.tekit.daemon.core.SystemContext
import app.tekit.protocol.DevicePolicy
import app.tekit.protocol.Endpoints

/**
 * Keeps tekit and [DevicePolicy.alwaysRunApps] in the OEM persistent-app list. It does not wait for
 * the App's policy: tekit is listed from the first pass.
 *
 * It reconciles against the set it last wrote: a package the App de-selects leaves the list, while
 * entries tekit never added stay untouched. The set is held in memory (guarded by the engine's
 * write mutex), so an entry de-selected while the daemon was down is left until the next teardown.
 */
internal class PersistentAppsEnsurer(private val system: SystemContext) : Ensurer {
    override val id = "persistent-apps"

    /** The packages this ensurer last wrote; only these are removed when they drop out of the policy. */
    private var applied: Set<String> = emptySet()

    override suspend fun apply(desired: DevicePolicy) {
        val wanted = packages(desired)
        val stale = applied - wanted.toSet()
        if (stale.isNotEmpty()) system.removePersistentApps(stale)
        system.ensurePersistentApps(wanted)
        applied = wanted.toSet()
    }

    override suspend fun restore(desired: DevicePolicy) {
        system.removePersistentApps((packages(desired).toSet() + applied))
        applied = emptySet()
    }

    private fun packages(desired: DevicePolicy): List<String> = listOf(Endpoints.APP_PACKAGE) + desired.alwaysRunApps
}
