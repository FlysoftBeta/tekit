package app.tekit.adb

internal data class ProfilePackageFact(val name: String, val flags: Int)

/**
 * The system packages retained in the Companion's managed profile. The framework copies the
 * parent user's system packages minus the disallowed set, so this allowlist is the complement
 * passed to createProfileForUserEvenWhenDisallowed.
 */
internal object ManagedProfilePackagePolicy {
    const val FLAG_SYSTEM = 0x00000001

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
