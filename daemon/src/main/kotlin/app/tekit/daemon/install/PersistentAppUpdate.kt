package app.tekit.daemon.install

import app.tekit.daemon.system.Packages
import app.tekit.daemon.system.ProviderClient
import app.tekit.daemon.system.SettingsStore

/** Keeps the old APK installed until the running process can be replaced as an ordinary app. */
internal class PersistentAppUpdate(
    private val settings: SettingsStore,
    private val providers: ProviderClient,
    private val packages: Packages,
) {
    /** Called after staging. The installer owns the returned protection through commit settlement. */
    fun prepare(packageName: String): AutoCloseable {
        val protection = settings.suspendPersistentApp(packageName)
        try {
            settings.confirmPersistentAppUnlisted(packageName, allowReload = protection.wasListed)
            providers.ensureOrdinaryProcess(packageName, packages, allUsers = true)
            return protection
        } catch (failure: Throwable) {
            try {
                protection.close()
            } catch (restoreFailure: Exception) {
                failure.addSuppressed(restoreFailure)
            }
            throw failure
        }
    }
}
