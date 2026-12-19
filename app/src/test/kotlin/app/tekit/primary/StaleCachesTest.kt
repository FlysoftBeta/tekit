package app.tekit.primary

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StaleCachesTest {
    @Test
    fun removesOnlyEntriesOlderThanTheProcess() {
        val root = Files.createTempDirectory("cache").toFile()
        try {
            val start = 1_000_000L
            val stale = File(root, "self-update/package-1.apk").apply { touch(start - 1) }
            val staleDir = File(root, "install/old")
            File(staleDir, "base.apk").touch(start - 1)
            staleDir.setLastModified(start - 1)
            val fresh = File(root, "install/new").apply { mkdirs(); setLastModified(start + 1) }
            val other = File(root, "dock/thumb.jpg").apply { touch(start - 1) }

            StaleCaches.sweep(root, start)

            assertFalse(stale.exists())
            assertFalse(staleDir.exists())
            assertTrue(fresh.exists())
            assertTrue(other.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    private fun File.touch(time: Long) {
        parentFile!!.mkdirs()
        writeText("x")
        setLastModified(time)
    }
}
