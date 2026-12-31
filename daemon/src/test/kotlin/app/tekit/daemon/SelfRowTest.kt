package app.tekit.daemon

import app.tekit.daemon.mdm.SelfRow
import app.tekit.protocol.Endpoints
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SelfRowTest {
    @Test
    fun buildsTheBootstrapSelfRowFromApkMetadata() {
        val row = SelfRow.fromApk(
            versionCode = 122,
            versionName = "3.2.0",
            signature = "ab".repeat(16),
            md5 = "cd".repeat(16),
            size = 117_937_650L,
        )

        assertEquals(Endpoints.SELF_APP_ID, row.appId)
        assertEquals("tekit", row.name)
        assertNull(row.iconUrl)
        assertEquals(Endpoints.APP_PACKAGE, row.packageName)
        assertEquals(Endpoints.SELF_DOWNLOAD_PREFIX + "cd".repeat(16) + ".apk", row.downloadUrl)
        assertEquals(0, row.type)
        assertEquals(117_937_650L, row.size)
        assertEquals(122, row.versionCode)
        assertEquals("3.2.0", row.versionName)
        assertEquals("ab".repeat(16), row.signature)
        assertEquals("cd".repeat(16), row.md5)
        assertEquals(5.0f, row.rating)
    }
}
