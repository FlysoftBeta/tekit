package app.tekit.daemon.system

import app.tekit.daemon.lifecyclePackages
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
internal class PersistentApps(private val settings: SettingsStore, private val providers: ProviderClient) {
    fun reconcile(policy: PersistentAppsPolicy, packages: Packages?) {
        settings.reconcilePersistentApps(policy.scope, policy.desired) { packageName ->
            packageName in PersistentAppsPolicy.FIXED || packages?.isInstalled(packageName) == true
        }
    }

    fun release(scope: Collection<String>, packages: Packages?) {
        settings.forgetPersistentApps(lifecyclePackages(scope + PersistentAppsPolicy.FIXED))
        // Hiding or uninstalling Main requires a process record the system can stop.
        if (packages != null && providers.isPersistent(Endpoints.APP_PACKAGE)) {
            settings.confirmPersistentAppUnlisted(Endpoints.APP_PACKAGE, allowReload = true)
            providers.ensureOrdinaryProcess(Endpoints.APP_PACKAGE, packages)
        }
    }
}
