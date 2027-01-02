package app.tekit.daemon

import app.tekit.protocol.HydrationState
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class HydrationMainAttachTest {
    @Test
    fun clearsTheOldPolicyBeforePublishingAppReady() {
        val hydration = Hydration(DaemonRuntime())
        hydration.onMainAttached(notHydrated = false) { fail("a hydrated attach must retain its policy") }
        var resets = 0

        hydration.onMainAttached(notHydrated = true) {
            assertEquals(HydrationState.HYDRATED, hydration.state)
            resets++
        }

        assertEquals(HydrationState.APP_READY, hydration.state)
        hydration.onMainAttached(notHydrated = true) { fail("an APP_READY reattach must retain its staged policy") }
        assertEquals(1, resets)
    }

    @Test
    fun firstAttachOfAPausedMainStartsInAppReady() {
        val hydration = Hydration(DaemonRuntime())

        hydration.onMainAttached(notHydrated = true) { fail("a new daemon has no policy to clear") }

        assertEquals(HydrationState.APP_READY, hydration.state)
    }
}
