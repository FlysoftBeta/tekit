package app.tekit

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProductRuntimeModeTest {
    @Test
    fun onlyThePrimaryOwnsTheProductStateFile() {
        assertFalse(ProductRuntimeMode.ownsProductState(RuntimeRole.COMPANION))
        assertFalse(ProductRuntimeMode.ownsProductState(RuntimeRole.UNSUPPORTED))
        assertTrue(ProductRuntimeMode.ownsProductState(RuntimeRole.PRIMARY))
    }

    @Test
    fun everyRoleRegistersTheDaemonListener() {
        for (role in RuntimeRole.entries) {
            assertTrue(role.name, ProductRuntimeMode.registersDaemonListener(role))
        }
    }
}
