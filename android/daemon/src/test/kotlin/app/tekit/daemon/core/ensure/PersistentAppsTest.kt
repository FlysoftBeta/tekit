package app.tekit.daemon.core.ensure

import app.tekit.daemon.core.SystemContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PersistentAppsTest {
    @Test
    fun `merging adds missing packages and keeps the others`() {
        assertEquals("a,b,app.tekit,c", SystemContext.mergePersistentApps("a,b", listOf("app.tekit", "c", "a")))
    }

    @Test
    fun `merging into an unset list starts it without delimiters`() {
        assertEquals("app.tekit", SystemContext.mergePersistentApps(null, listOf("app.tekit")))
    }

    @Test
    fun `merging is a no-op when every package is listed`() {
        assertNull(SystemContext.mergePersistentApps("a,app.tekit,b", listOf("app.tekit", "a")))
    }

    @Test
    fun `removing drops only the given packages`() {
        assertEquals("a,b", SystemContext.withoutPersistentApps("a,app.tekit,b", listOf("app.tekit", "z")))
    }

    @Test
    fun `removing nothing listed is a no-op`() {
        assertNull(SystemContext.withoutPersistentApps("a,b", listOf("z")))
    }

    @Test
    fun `removing the last package leaves an empty list`() {
        assertEquals("", SystemContext.withoutPersistentApps("app.tekit", listOf("app.tekit")))
    }
}
