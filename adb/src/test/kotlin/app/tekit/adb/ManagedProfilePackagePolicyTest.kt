package app.tekit.adb

import org.junit.Assert.assertEquals
import org.junit.Test

class ManagedProfilePackagePolicyTest {
    @Test
    fun onlySystemPackagesOutsideTheAllowlistAreDisallowed() {
        val packages = listOf(
            ProfilePackageFact("com.android.settings", ManagedProfilePackagePolicy.FLAG_SYSTEM),
            ProfilePackageFact("com.vendor.helper", ManagedProfilePackagePolicy.FLAG_SYSTEM),
            ProfilePackageFact("com.example.user", 0),
            ProfilePackageFact("com.vendor.helper", ManagedProfilePackagePolicy.FLAG_SYSTEM),
            ProfilePackageFact("", ManagedProfilePackagePolicy.FLAG_SYSTEM),
        )

        assertEquals(listOf("com.vendor.helper"), ManagedProfilePackagePolicy.disallowedPackages(packages))
    }

    @Test
    fun retainedPackagesIncludeTheEngineeringModeEntry() {
        assertEquals(true, "com.sprd.engineermode" in ManagedProfilePackagePolicy.RETAINED)
        assertEquals(true, "com.android.settings" in ManagedProfilePackagePolicy.RETAINED)
    }

    @Test
    fun profileCreationUsesTheUserTypeSignatureFromAndroid11() {
        assertEquals(false, profileCreationPrefersUserType(29))
        assertEquals(true, profileCreationPrefersUserType(30))
    }
}
