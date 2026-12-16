package app.tekit.daemon.profile

import org.junit.Assert.assertEquals
import org.junit.Test

class ProfileSetupPackagesTest {
    @Test
    fun `the packages file treats every non-blank line as a system package`() {
        val packages = ProfileSetupPackages.systemPackages(
            " android \n\ncom.example.a\r\n com.android.settings \n",
        )

        assertEquals(
            listOf(
                SystemPackage("android", isSystem = true),
                SystemPackage("com.example.a", isSystem = true),
                SystemPackage("com.android.settings", isSystem = true),
            ),
            packages,
        )
    }

    @Test
    fun `the retained packages are removed and the rest is sorted and deduplicated`() {
        val disallowed = ProfileSetupPackages.disallowedPackages(
            """
            com.example.z
            android
            com.android.settings
            com.example.a
            com.example.z
            com.sprd.engineermode
            """.trimIndent(),
        )

        assertEquals(listOf("com.example.a", "com.example.z"), disallowed)
    }

    @Test
    fun `an empty packages file disallows nothing`() {
        assertEquals(emptyList<String>(), ProfileSetupPackages.disallowedPackages(" \n\n"))
    }
}
