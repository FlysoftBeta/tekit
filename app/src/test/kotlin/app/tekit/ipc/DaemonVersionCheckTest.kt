package app.tekit.ipc

import app.tekit.BuildConfig
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DaemonVersionCheckTest {
    @Test
    fun matchingProductVersionIsAccepted() {
        assertTrue(DaemonVersionCheck.matches(BuildConfig.PRODUCT_VERSION))
    }

    @Test
    fun missingAndDifferentProductVersionsAreRejected() {
        assertFalse(DaemonVersionCheck.matches(null))
        assertFalse(DaemonVersionCheck.matches(""))
        assertFalse(DaemonVersionCheck.matches(" "))
        assertFalse(DaemonVersionCheck.matches("${BuildConfig.PRODUCT_VERSION} "))
        assertFalse(DaemonVersionCheck.matches(BuildConfig.VERSION_CODE.toString()))
        assertFalse(DaemonVersionCheck.matches(BuildConfig.VERSION_NAME))
    }
}
