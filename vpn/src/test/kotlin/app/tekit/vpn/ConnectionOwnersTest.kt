package app.tekit.vpn

import app.tekit.vpn.ConnectionOwnerNames.InstalledPackage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ConnectionOwnersTest {
    @Test
    fun onlyMatchesTheFullUidOfAnInstalledPackage() {
        val names = ConnectionOwnerNames(listOf(InstalledPackage(1_010_061, "example.installed", null)))

        assertEquals("example.installed", names[1_010_061])
        assertNull(names[10_061])
        assertNull(names[1_110_061])
    }

    @Test
    fun usesTheSharedUserIdWhenSeveralInstalledPackagesShareAUid() {
        val names = ConnectionOwnerNames(
            listOf(
                InstalledPackage(1_010_062, "example.first", "example.shared"),
                InstalledPackage(1_010_062, "example.second", "example.shared"),
                InstalledPackage(1_010_063, "example.single", "example.other"),
            ),
        )

        assertEquals("example.shared", names[1_010_062])
        assertNull(names[10_062])
        assertEquals("example.single", names[1_010_063])
    }
}
