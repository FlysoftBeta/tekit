package app.tekit.daemon

import app.tekit.protocol.Endpoints
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HydrationMainProcessTest {
    @Test
    fun companionProcessDoesNotCountAsMain() {
        assertFalse(isMainHydrationProcess(Endpoints.APP_PACKAGE, 1_010_370))
        assertTrue(isMainHydrationProcess(Endpoints.APP_PACKAGE, 10_370))
    }

    @Test
    fun otherOwnerProcessesDoNotCountAsMain() {
        assertFalse(isMainHydrationProcess("${Endpoints.APP_PACKAGE}:documents", 10_370))
        assertFalse(isMainHydrationProcess(Endpoints.APP_PACKAGE, -1))
    }
}
