package app.tekit.daemon.profile

/** A package name and its `ApplicationInfo.flags`. */
internal data class ProfilePackageFact(val name: String, val flags: Int)

/**
 * Reference calculation for the 14-package retention policy. It maps a package inventory to
 * `disallowedPackages` without platform calls. Android selects the initial package set for DPC
 * deployment.
 */
internal object ManagedProfilePackagePolicy {
    /** `ApplicationInfo.FLAG_SYSTEM`. */
    const val FLAG_SYSTEM = 0x00000001

    /** `ApplicationInfo.FLAG_UPDATED_SYSTEM_APP`; it does not remove `FLAG_SYSTEM`. */
    const val FLAG_UPDATED_SYSTEM_APP = 0x00000080

    val RETAINED: List<String> = listOf(
        "android",
        "android.auto_generated_rro__",
        "android.ext.shared",
        "android.ext.services",
        "com.android.providers.settings",
        "com.android.packageinstaller",
        "com.android.webview",
        "com.android.providers.media",
        "com.android.documentsui",
        "com.android.externalstorage",
        "com.android.providers.downloads",
        "com.android.settings",
        "com.android.keychain",
        "com.sprd.engineermode",
    )

    private val retainedSet: Set<String> = RETAINED.toSet()

    fun disallowedPackages(packages: Iterable<ProfilePackageFact>): List<String> = packages.asSequence()
        .filter { it.flags and FLAG_SYSTEM != 0 }
        .map { it.name }
        .filter { it.isNotBlank() && it !in retainedSet }
        .distinct()
        .sorted()
        .toList()
}
