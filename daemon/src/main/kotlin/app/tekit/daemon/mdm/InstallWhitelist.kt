package app.tekit.daemon.mdm

import app.tekit.daemon.system.SettingsStore

/**
 * The install whitelist follows the packages each lifecycle operation acts on: installing,
 * owning, restoring or unhiding a package adds it; hiding, uninstalling or tearing it down
 * removes it. Main is an ordinary member of every package set here.
 */
internal object InstallWhitelist {
    fun add(settings: SettingsStore, packages: Collection<String>) {
        if (packages.isNotEmpty()) settings.addInstallWhitelist(packages)
    }

    fun add(settings: SettingsStore, packageName: String) = add(settings, listOf(packageName))

    fun remove(settings: SettingsStore, packages: Collection<String>) {
        if (packages.isNotEmpty()) settings.removeInstallWhitelist(packages)
    }

    fun remove(settings: SettingsStore, packageName: String) = remove(settings, listOf(packageName))
}
