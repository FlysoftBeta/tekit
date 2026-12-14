package app.tekit.dock

import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DockCacheTest {
    @Test
    fun `a card key has a stable, path-safe file name`() {
        assertEquals(
            "7afaa346b4bf92bf9dc21e9ae809887412a86beb766842e99df7fee6573a4781",
            dockCacheEntryName("task-1"),
        )
        val component = dockCacheEntryName("com.a/com.a.Main")
        assertTrue(component.none { it == '/' || it == '\\' || it == '$' })
        assertEquals(64, component.length)
        assertEquals(component, dockCacheEntryName("com.a/com.a.Main"))
    }

    @Test
    fun `a thumbnail record round-trips`() {
        val record = DockThumbnailRecord(time = 42, seed = 0x12345678, dark = true)
        assertEquals(record, DockCacheCodec.decodeThumbnail(DockCacheCodec.encode(record)))
    }

    @Test
    fun `an icon record round-trips`() {
        val record = DockIconRecord(fingerprint = 7, seed = 3)
        assertEquals(record, DockCacheCodec.decodeIcon(DockCacheCodec.encode(record)))
    }

    @Test
    fun `a record of another version is a miss`() {
        assertNull(DockCacheCodec.decodeThumbnail("""{"version":2,"time":1,"seed":2,"dark":null}"""))
        assertNull(DockCacheCodec.decodeIcon("""{"version":2,"fingerprint":1,"seed":2}"""))
    }

    @Test
    fun `an unknown field is a miss`() {
        assertNull(DockCacheCodec.decodeThumbnail("""{"version":1,"time":1,"seed":2,"dark":null,"extra":1}"""))
        assertNull(DockCacheCodec.decodeIcon("""{"version":1,"fingerprint":1,"seed":2,"extra":1}"""))
    }

    @Test
    fun `pruning keeps only the given card keys`() {
        val root = Files.createTempDirectory("dock-cache").toFile()
        val cache = DockCache(root)
        val kept = cache.thumbnailFile("task-1").apply {
            parentFile?.mkdirs()
            writeText("kept")
        }
        val dropped = cache.thumbnailFile("task-2").apply {
            parentFile?.mkdirs()
            writeText("dropped")
        }
        val keptIcon = cache.iconFile("com.a").apply {
            parentFile?.mkdirs()
            writeText("kept")
        }
        val droppedIcon = cache.iconFile("com.b").apply {
            parentFile?.mkdirs()
            writeText("dropped")
        }

        cache.pruneThumbnails(setOf("task-1"))
        cache.pruneIcons(setOf("com.a"))

        assertTrue(kept.isFile)
        assertFalse(dropped.exists())
        assertTrue(keptIcon.isFile)
        assertFalse(droppedIcon.exists())
        root.deleteRecursively()
    }
}
