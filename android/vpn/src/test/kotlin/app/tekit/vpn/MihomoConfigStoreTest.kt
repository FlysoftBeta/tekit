package app.tekit.vpn

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MihomoConfigStoreTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private fun store(): MihomoConfigStore = MihomoConfigStore(temporary.root)

    @Test
    fun `the default profile is created and generated mihomo entries stay hidden`() {
        val store = store()
        File(temporary.root, "ui").mkdirs()
        File(temporary.root, "ui/index.html").writeText("dashboard")
        File(temporary.root, "cache.db").writeText("cache")
        File(temporary.root, ".cache").mkdirs()
        File(temporary.root, "rules").mkdirs()
        File(temporary.root, "rules/custom.yaml").writeText("payload: []")

        store.ensureProfile()

        val root = store.list("")
        assertEquals(listOf("rules", "profile.yaml"), root.map { it.name })
        assertTrue(root.first { it.name == "rules" }.directory)
        assertEquals(ProfileStore.DEFAULT_PROFILE, File(temporary.root, "profile.yaml").readText())
        assertEquals(listOf("custom.yaml"), store.list("rules").map { it.name })
        assertFalse(root.any { it.name == "ui" || it.name == "cache.db" || it.name == ".cache" })
    }

    @Test
    fun `text round trips and binary content is rejected`() {
        val store = store()
        store.createFile("config.yaml")
        store.writeText("config.yaml", "proxies: []\nrules:\n  - MATCH,DIRECT\n")
        assertEquals("proxies: []\nrules:\n  - MATCH,DIRECT\n", store.readText("config.yaml"))

        File(temporary.root, "binary.dat").writeBytes(byteArrayOf(0, 1, 2))
        assertThrows(java.io.IOException::class.java) { store.readText("binary.dat") }

        File(temporary.root, "invalid.txt").writeBytes(byteArrayOf(0xc3.toByte(), 0x28))
        assertThrows(java.io.IOException::class.java) { store.readText("invalid.txt") }
    }

    @Test
    fun `absolute paths and parent traversal are rejected`() {
        val store = store()
        assertThrows(IllegalArgumentException::class.java) { store.readText("../outside.yaml") }
        assertThrows(IllegalArgumentException::class.java) { store.writeText("/tmp/outside.yaml", "x") }
        assertThrows(IllegalArgumentException::class.java) { store.createFile("nested/../../outside.yaml") }
    }

    @Test
    fun `create rename and delete operate inside the root`() {
        val store = store()
        store.createDirectory("rules")
        store.createFile("rules/custom.yaml")
        store.writeText("rules/custom.yaml", "payload:\n  - DOMAIN,example.com\n")

        val renamed = store.rename("rules/custom.yaml", "renamed.yaml")
        assertEquals("rules/renamed.yaml", renamed)
        assertEquals("payload:\n  - DOMAIN,example.com\n", store.readText(renamed))

        assertEquals("rules/renamed.yaml", store.rename("rules/renamed.yaml", "renamed.yaml"))
        store.createFile("rules/other.yaml")
        assertThrows(java.io.IOException::class.java) { store.rename("rules/renamed.yaml", "other.yaml") }
        assertThrows(IllegalArgumentException::class.java) { store.rename("rules/renamed.yaml", "a/b") }

        store.delete("rules")
        assertFalse(File(temporary.root, "rules").exists())
    }
}
