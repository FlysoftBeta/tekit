package app.tekit.daemon

import app.tekit.protocol.Endpoints
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class AppBridgeTargetsTest {
    @Test
    fun mainTargetIsNotADaemonTarget() {
        assertThrows(IllegalArgumentException::class.java) {
            daemonBridgeTargets(Endpoints.USER_ID)
        }
    }

    @Test
    fun managedTargetHasTheMainUserCompanionBridge() {
        for (targetUserId in listOf(1, 10, 11, Endpoints.MAX_USER_ID)) {
            val targets = daemonBridgeTargets(targetUserId)

            assertEquals(BridgeTarget(targetUserId, targetUserId), targets.primary)
            assertEquals(
                BridgeTarget(Endpoints.USER_ID, Endpoints.USER_ID),
                targets.companion,
            )
        }
    }
}
