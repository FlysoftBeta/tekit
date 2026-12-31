package app.tekit.daemon

import org.junit.Assert.assertEquals
import org.junit.Test

class LifecyclePackagesTest {
    @Test
    fun trimsDropsBlankAndDeduplicatesWithoutSpecialPackages() {
        val packages = lifecyclePackages(
            listOf(
                "",
                "   ",
                " com.example.one ",
                "app.tekit",
                "com.example.one",
                "com.example.two",
            ),
        )

        assertEquals(listOf("com.example.one", "app.tekit", "com.example.two"), packages)
    }
}
