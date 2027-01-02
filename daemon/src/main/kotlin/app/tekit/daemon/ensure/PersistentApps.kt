package app.tekit.daemon.ensure

import app.tekit.daemon.system.Packages
import app.tekit.daemon.system.SettingsStore
import app.tekit.protocol.DevicePolicy
import app.tekit.protocol.Endpoints

internal data class PersistentAppsPolicy(val scope: Set<String>, val desired: Set<String>) {
    companion object {
        val EMPTY = PersistentAppsPolicy(emptySet(), emptySet())
        val FIXED = setOf(Endpoints.APP_PACKAGE, Endpoints.ENGINEER_MODE_PACKAGE)
        private val PACKAGE_NAME = Regex("[A-Za-z0-9._]{1,255}")

        fun from(policy: DevicePolicy, managedApps: List<String>?, previousScope: Set<String>): PersistentAppsPolicy {
            val configured = packageNames(policy.alwaysRunApps)
            val managed = managedApps?.let(::packageNames) ?: (previousScope + configured)
            return PersistentAppsPolicy(scope = managed + FIXED, desired = configured.intersect(managed) + FIXED)
        }

        private fun packageNames(packages: List<String>): Set<String> =
            packages.map(String::trim).filterTo(mutableSetOf()) { it.matches(PACKAGE_NAME) }
    }
}

/** Reconciles the whitelist inside Main's scope while the engine holds the lifecycle write permit. */
internal class PersistentApps(private val settings: SettingsStore) {
    fun reconcile(policy: PersistentAppsPolicy, packages: Packages?) = guardEnsure("persistent-apps") {
        settings.reconcilePersistentApps(policy.scope, policy.desired) { packageName ->
            packageName in PersistentAppsPolicy.FIXED || packages?.isInstalled(packageName) == true
        }
    }
}
