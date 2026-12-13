package app.tekit.daemon.install

import app.tekit.protocol.MdmRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class InstalledRowTest {
    @Test
    fun leavesTheRowAloneWhenTheInstalledVersionMatches() {
        val row = row(versionCode = 7, versionName = "7.0")

        assertSame(row, InstalledRow.rewrite(row, 7, "7.0"))
    }

    @Test
    fun takesTheInstalledVersionWhenAnAlreadyNewerPackageWasKept() {
        val row = row(versionCode = 7, versionName = "7.0")

        val rewritten = InstalledRow.rewrite(row, 9, "9.1")

        assertEquals(9, rewritten.versionCode)
        assertEquals("9.1", rewritten.versionName)
    }

    @Test
    fun keepsTheRequestedApkSignatureMd5AndSize() {
        val row = row(versionCode = 7, versionName = "7.0")

        val rewritten = InstalledRow.rewrite(row, 9, "9.1")

        assertEquals(row.appId, rewritten.appId)
        assertEquals(row.packageName, rewritten.packageName)
        assertEquals(row.signature, rewritten.signature)
        assertEquals(row.md5, rewritten.md5)
        assertEquals(row.size, rewritten.size)
    }

    private fun row(versionCode: Int, versionName: String): MdmRow = MdmRow(
        appId = 42L,
        name = "Example",
        packageName = "com.example.app",
        downloadUrl = "https://example.com/app.apk",
        type = 1,
        size = 1_024L,
        versionCode = versionCode,
        versionName = versionName,
        signature = "fedcba9876543210fedcba9876543210",
        md5 = "0123456789abcdef0123456789abcdef",
        rating = 4.5f,
    )
}
