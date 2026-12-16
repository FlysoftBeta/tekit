package app.tekit.daemon.profile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemPackageFilterTest {
    @Test
    fun retainsExactlyTheProductPackageSet() {
        assertEquals(14, SystemPackageFilter.RETAINED.size)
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
            SystemPackageFilter.RETAINED.toSet(),
        )
    }

    @Test
    fun aSystemPackageOutsideTheRetainedSetIsDisallowed() {
        val disallowed = SystemPackageFilter.disallowedPackages(
            listOf(SystemPackage("com.example.system", isSystem = true)),
        )

        assertEquals(listOf("com.example.system"), disallowed)
    }

    @Test
    fun aRetainedSystemPackageIsKept() {
        val disallowed = SystemPackageFilter.disallowedPackages(
            listOf(
                SystemPackage("android", isSystem = true),
                SystemPackage("com.android.settings", isSystem = true),
                SystemPackage("com.sprd.engineermode", isSystem = true),
            ),
        )

        assertTrue(disallowed.isEmpty())
    }

    @Test
    fun aNonSystemPackageIsKept() {
        val disallowed = SystemPackageFilter.disallowedPackages(
            listOf(SystemPackage("app.tekit", isSystem = false)),
        )

        assertTrue(disallowed.isEmpty())
    }

    @Test
    fun anUpdatedSystemPackageStillCountsAsSystem() {
        val updatedSystem = SystemPackageFilter.FLAG_SYSTEM or
            SystemPackageFilter.FLAG_UPDATED_SYSTEM_APP

        assertTrue(SystemPackageFilter.isSystemPackage(updatedSystem))
        assertFalse(SystemPackageFilter.isSystemPackage(SystemPackageFilter.FLAG_UPDATED_SYSTEM_APP))
        assertTrue(SystemPackageFilter.isSystemPackage(SystemPackageFilter.FLAG_SYSTEM))

        val disallowed = SystemPackageFilter.disallowedPackages(
            listOf(SystemPackage("com.example.updated", isSystem = true)),
        )
        assertEquals(listOf("com.example.updated"), disallowed)
    }

    @Test
    fun outputIsSortedAndDeduplicated() {
        val disallowed = SystemPackageFilter.disallowedPackages(
            listOf(
                SystemPackage("com.example.z", isSystem = true),
                SystemPackage("com.example.a", isSystem = true),
                SystemPackage("com.example.z", isSystem = true),
                SystemPackage("com.example.m", isSystem = true),
                SystemPackage("com.example.m", isSystem = false),
                SystemPackage("app.tekit", isSystem = false),
                SystemPackage("com.android.settings", isSystem = true),
            ),
        )

        assertEquals(
            listOf("com.example.a", "com.example.m", "com.example.z"),
            disallowed,
        )
    }
}
