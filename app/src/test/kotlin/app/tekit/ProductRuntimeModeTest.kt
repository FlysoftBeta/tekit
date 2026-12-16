package app.tekit

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProductRuntimeModeTest {
    @Test
    fun theCompanionKeepsNoProductStateFile() {
        assertFalse(ProductRuntimeMode.ownsProductState(RuntimeRole.COMPANION))
    }

    @Test
    fun primaryAndUnsupportedKeepTheProductStateFile() {
        assertTrue(ProductRuntimeMode.ownsProductState(RuntimeRole.PRIMARY))
        assertTrue(ProductRuntimeMode.ownsProductState(RuntimeRole.UNSUPPORTED))
    }

    @Test
    fun everyRoleRegistersTheDaemonListener() {
        for (role in RuntimeRole.entries) {
            assertTrue(role.name, ProductRuntimeMode.registersDaemonListener(role))
        }
    }
}
