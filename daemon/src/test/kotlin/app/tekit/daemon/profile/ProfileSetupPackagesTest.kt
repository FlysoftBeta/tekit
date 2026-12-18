package app.tekit.daemon.profile

import org.junit.Assert.assertEquals
import org.junit.Test

class ProfileSetupPackagesTest {
    @Test
    fun `the App policy keeps only system packages outside the retained set`() {
        val facts = listOf(
            ProfilePackageFact("android", SystemPackageFilter.FLAG_SYSTEM),
            ProfilePackageFact("com.android.settings", SystemPackageFilter.FLAG_SYSTEM),
            ProfilePackageFact("com.sprd.engineermode", SystemPackageFilter.FLAG_SYSTEM),
            ProfilePackageFact("com.example.system", SystemPackageFilter.FLAG_SYSTEM),
            ProfilePackageFact("app.tekit", 0),
        )

        assertEquals(
            listOf("com.example.system"),
            ProfileSetupPackages.disallowedPackages(facts),
        )
    }

    @Test
    fun `updated system packages still count as system packages`() {
        val updatedSystem = SystemPackageFilter.FLAG_SYSTEM or
            SystemPackageFilter.FLAG_UPDATED_SYSTEM_APP
        val facts = listOf(
            ProfilePackageFact("com.example.updated", updatedSystem),
            ProfilePackageFact(
                "com.example.updated-only",
                SystemPackageFilter.FLAG_UPDATED_SYSTEM_APP,
            ),
            ProfilePackageFact("com.example.user", 0),
        )

        assertEquals(
            listOf("com.example.updated"),
            ProfileSetupPackages.disallowedPackages(facts),
        )
    }

    @Test
    fun `the policy sorts and deduplicates package names`() {
        val facts = listOf(
            ProfilePackageFact("com.example.z", SystemPackageFilter.FLAG_SYSTEM),
            ProfilePackageFact("com.example.a", SystemPackageFilter.FLAG_SYSTEM),
            ProfilePackageFact("com.example.z", SystemPackageFilter.FLAG_SYSTEM),
            ProfilePackageFact(" ", SystemPackageFilter.FLAG_SYSTEM),
        )

        assertEquals(
            listOf("com.example.a", "com.example.z"),
            ProfileSetupPackages.disallowedPackages(facts),
        )
    }

    @Test
    fun `no package facts disallow nothing`() {
        assertEquals(emptyList<String>(), ProfileSetupPackages.disallowedPackages(emptyList()))
    }
}
