package app.tekit.ui

import app.tekit.primary.apps.LocalApk
import app.tekit.primary.apps.PackageVersion
import org.junit.Assert.assertEquals
import org.junit.Test

class InstallVersionTest {
    @Test
    fun anApkWithoutAVersionNameFallsBackToItsFullVersionCode() {
        val apk = LocalApk("example.app", 0x1_0000_0007L, null, "signature", "digest", 1L, "Example")

        assertEquals("4294967303", apk.versionName)
    }

    @Test
    fun distinctLongVersionCodesDetermineTheInstallAction() {
        val current = PackageVersion("1.7", 0x1_0000_0007L)
        val newer = PackageVersion("2.7", 0x2_0000_0007L)

        assertEquals(VersionChangeKind.UPGRADE, versionChangeOf(newer, current))
        assertEquals(VersionChangeKind.DOWNGRADE, versionChangeOf(current, newer))
        assertEquals(VersionChangeKind.REINSTALL, versionChangeOf(current, current))
    }
}
