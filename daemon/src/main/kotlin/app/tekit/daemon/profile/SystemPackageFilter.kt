package app.tekit.daemon.profile

/** One installed package and whether its `ApplicationInfo.flags` marks it as a system package. */
internal data class SystemPackage(val name: String, val isSystem: Boolean)

/**
 * Builds the `disallowedPackages` list of a newly created managed profile.
 *
 * The system packages are the ones that carry `ApplicationInfo.FLAG_SYSTEM`. An updated system app
 * still carries that flag alongside `FLAG_UPDATED_SYSTEM_APP`, so the updated flag is never a reason
 * to let a package into the profile. The retained packages are exactly the 14 packages the
 * product requires in the profile; every other system package is disallowed. The result is sorted
 * and deduplicated so the same installed set always produces the same `String[]`.
 */
internal object SystemPackageFilter {
    /** `ApplicationInfo.FLAG_SYSTEM`; the only flag that makes a package a system package here. */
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

    fun isSystemPackage(flags: Int): Boolean = flags and FLAG_SYSTEM != 0

    fun disallowedPackages(
        packages: List<SystemPackage>,
        retained: Set<String> = retainedSet,
    ): List<String> = packages.asSequence()
        .filter { it.isSystem && it.name.isNotBlank() && it.name !in retained }
        .map { it.name }
        .distinct()
        .sorted()
        .toList()
}
