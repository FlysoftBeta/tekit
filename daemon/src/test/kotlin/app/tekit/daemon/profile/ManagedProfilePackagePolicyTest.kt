package app.tekit.daemon.profile

import org.junit.Assert.assertEquals
import org.junit.Test

class ManagedProfilePackagePolicyTest {
    @Test
    fun retainsExactlyTheReferencePackageSet() {
        assertEquals(14, ManagedProfilePackagePolicy.RETAINED.size)
        assertEquals(
            setOf(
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
            ),
            ManagedProfilePackagePolicy.RETAINED.toSet(),
        )
    }

    @Test
    fun onlySystemPackagesOutsideTheRetainedSetAreDisallowed() {
        val flags = ManagedProfilePackagePolicy.FLAG_SYSTEM
        val disallowed = ManagedProfilePackagePolicy.disallowedPackages(
            ManagedProfilePackagePolicy.RETAINED.map { ProfilePackageFact(it, flags) } + listOf(
                ProfilePackageFact("com.example.system", flags),
                ProfilePackageFact("app.tekit", flags = 0),
            ),
        )

        assertEquals(listOf("com.example.system"), disallowed)
    }

    @Test
    fun anUpdatedSystemPackageStillCountsAsSystem() {
        val updatedOnly = ManagedProfilePackagePolicy.FLAG_UPDATED_SYSTEM_APP
        val updatedSystem = ManagedProfilePackagePolicy.FLAG_SYSTEM or updatedOnly
        val disallowed = ManagedProfilePackagePolicy.disallowedPackages(
            listOf(
                ProfilePackageFact("com.example.updated", updatedSystem),
                ProfilePackageFact("com.example.updated-only", updatedOnly),
            ),
        )

        assertEquals(listOf("com.example.updated"), disallowed)
    }

    @Test
    fun outputIsSortedAndDeduplicatedAndOmitsBlankNames() {
        val flags = ManagedProfilePackagePolicy.FLAG_SYSTEM
        val disallowed = ManagedProfilePackagePolicy.disallowedPackages(
            listOf(
                ProfilePackageFact("com.example.z", flags),
                ProfilePackageFact("com.example.a", flags),
                ProfilePackageFact("com.example.z", flags),
                ProfilePackageFact("com.example.m", flags),
                ProfilePackageFact("com.example.m", flags = 0),
                ProfilePackageFact(" ", flags),
            ),
        )

        assertEquals(
            listOf("com.example.a", "com.example.m", "com.example.z"),
            disallowed,
        )
    }

    @Test
    fun emptyInventoryProducesAnEmptyArgument() {
        assertEquals(emptyList<String>(), ManagedProfilePackagePolicy.disallowedPackages(emptyList()))
    }
}
