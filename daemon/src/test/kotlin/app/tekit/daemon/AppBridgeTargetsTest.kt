package app.tekit.daemon

import app.tekit.protocol.Endpoints
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppBridgeTargetsTest {
    @Test
    fun mainTargetHasOnlyThePrimaryBridge() {
        val targets = daemonBridgeTargets(Endpoints.USER_ID)

        assertEquals(BridgeTarget(Endpoints.USER_ID, Endpoints.USER_ID), targets.primary)
        assertNull(targets.companion)
    }

    @Test
    fun managedTargetHasAMainUserCompanionBridge() {
        for (targetUserId in listOf(10, 11, Endpoints.MAX_USER_ID)) {
            val targets = daemonBridgeTargets(targetUserId)

            assertEquals(BridgeTarget(targetUserId, targetUserId), targets.primary)
            assertEquals(
                BridgeTarget(Endpoints.USER_ID, Endpoints.USER_ID),
                targets.companion,
            )
        }
    }
}
