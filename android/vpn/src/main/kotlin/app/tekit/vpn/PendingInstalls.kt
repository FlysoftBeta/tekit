package app.tekit.vpn

import java.util.Collections

/**
 * Packages whose install has started but is not yet recorded in `AppState.managedApps`.
 *
 * The OEM launcher asks for `getHidingApps` when the package is added, which is before the install
 * call returns. The MITM reads this process-wide set so the answer already hides the new package;
 * the App adds the name before starting the install and removes it once `managedApps` is persisted.
 */
object PendingInstalls {
    private val packages = Collections.synchronizedSet(LinkedHashSet<String>())

    fun add(packageName: String) {
        if (packageName.isNotEmpty()) {
            packages.add(packageName)
        }
    }

    fun remove(packageName: String) {
        packages.remove(packageName)
    }

    fun snapshot(): List<String> = synchronized(packages) { packages.toList() }
}
