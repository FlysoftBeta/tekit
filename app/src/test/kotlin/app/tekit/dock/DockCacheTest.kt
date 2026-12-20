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
    fun `an icon record round-trips`() {
        val record = DockIconRecord(fingerprint = 7, seed = 3)
        assertEquals(record, DockCacheCodec.decodeIcon(DockCacheCodec.encode(record)))
    }

    @Test
    fun `a record of another version is a miss`() {
        assertNull(DockCacheCodec.decodeIcon("""{"version":2,"fingerprint":1,"seed":2}"""))
    }

    @Test
    fun `an unknown field is a miss`() {
        assertNull(DockCacheCodec.decodeIcon("""{"version":1,"fingerprint":1,"seed":2,"extra":1}"""))
    }

    @Test
    fun `clearing old thumbnails preserves the icon cache`() {
        val root = Files.createTempDirectory("dock-cache").toFile()
        val cache = DockCache(root)
        val thumbs = root.resolve("thumbs").apply { mkdirs() }
        val thumbnail = thumbs.resolve("thumbnail.jpg").apply { writeText("image") }
        val sidecar = thumbs.resolve("thumbnail.json").apply { writeText("metadata") }
        val icon = cache.iconFile("com.a").apply {
            parentFile?.mkdirs()
            writeText("icon")
        }

        cache.clearStoredThumbnails()

        assertFalse(thumbnail.exists())
        assertFalse(sidecar.exists())
        assertTrue(icon.isFile)
        root.deleteRecursively()
    }

    @Test
    fun `pruning keeps only the given icon keys`() {
        val root = Files.createTempDirectory("dock-cache").toFile()
        val cache = DockCache(root)
        val keptIcon = cache.iconFile("com.a").apply {
            parentFile?.mkdirs()
            writeText("kept")
        }
        val droppedIcon = cache.iconFile("com.b").apply {
            parentFile?.mkdirs()
            writeText("dropped")
        }

        cache.pruneIcons(setOf("com.a"))

        assertTrue(keptIcon.isFile)
        assertFalse(droppedIcon.exists())
        root.deleteRecursively()
    }
}
