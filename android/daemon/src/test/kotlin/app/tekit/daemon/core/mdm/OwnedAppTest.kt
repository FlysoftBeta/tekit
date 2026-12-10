package app.tekit.daemon.core.mdm

import app.tekit.protocol.Endpoints
import app.tekit.protocol.MdmApp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OwnedAppTest {
    private fun app(packageName: String) = MdmApp(
        appId = 7,
        name = "An App",
        packageName = packageName,
        downloadUrl = "https://example.test/a.apk",
        versionCode = 3,
        versionName = "1.0",
        size = 10,
        rating = 4,
        md5 = "md5",
        signature = "sig",
    )

    @Test
    fun `an install payload for a third-party package is a managed app`() {
        val owned = OwnedApp.of(app("com.example"))
        assertTrue(owned is OwnedApp.Managed)
        assertEquals("com.example", owned.packageName)
        // The managed base row carries the payload's own metadata.
        assertEquals(3, owned.baseRow().versionCode)
        assertEquals("com.example", owned.baseRow().packageName)
    }

    @Test
    fun `an install payload for tekit's own package is self, never built from the payload`() {
        // Even a payload that claims to be app.tekit resolves to Self, so its row is derived from the
        // release manifest rather than the caller-supplied fields.
        val owned = OwnedApp.of(app(Endpoints.APP_PACKAGE))
        assertEquals(OwnedApp.Self, owned)
    }
}
