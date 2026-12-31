package app.tekit.install

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class InstalledApkDigestsTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun reusesDigestUntilTheInstalledApkIsReplaced() {
        val source = temp.newFile("base.apk").apply { writeText("old") }
        val modified = source.lastModified()
        var cached: String? = null
        val old = readInstalledApkDigest(source, 123, 1000, cached) { cached = it }
        assertEquals(old, readInstalledApkDigest(source, 123, 1000, cached) { error("cache miss") })

        source.writeText("new")
        assertTrue(source.setLastModified(modified))
        val replacement = readInstalledApkDigest(source, 123, 2000, cached) { cached = it }
        assertEquals(old.size, replacement.size)
        assertNotEquals(old.md5, replacement.md5)
        assertEquals(replacement, readInstalledApkDigest(source, 123, 2000, cached) { error("cache miss") })
    }

    @Test
    fun rebuildsMalformedEntriesAndRequiresAnExistingApk() {
        val source = temp.newFile("base.apk").apply { writeText("abc") }
        var cached: String? = "{"
        val digest = readInstalledApkDigest(source, 123, 1000, cached) { cached = it }
        assertEquals("900150983cd24fb0d6963f7d28e17f72", digest.md5)

        assertTrue(source.delete())
        assertThrows(IOException::class.java) {
            readInstalledApkDigest(source, 123, 1000, cached) { error("missing APK was cached") }
        }
    }
}
