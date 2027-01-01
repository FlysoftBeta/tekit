package app.tekit.daemon

import app.tekit.protocol.HydrationState
import app.tekit.protocol.Methods
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HydrationGateTest {
    @Test
    fun hydratedAcceptsTheNormalSurface() {
        assertTrue(HydrationGate.allows(Methods.SystemPolicy.name, HydrationState.HYDRATED))
        assertTrue(HydrationGate.allows(Methods.SystemDehydrate.name, HydrationState.HYDRATED))
        assertTrue(HydrationGate.allows(Methods.MdmApps.name, HydrationState.HYDRATED))
        assertFalse(HydrationGate.allows(Methods.SystemHydrateApps.name, HydrationState.HYDRATED))
        assertFalse(
            HydrationGate.allows(Methods.SystemHydrateComplete.name, HydrationState.HYDRATED),
        )
        assertFalse(HydrationGate.allows(Methods.SystemHydrateApply.name, HydrationState.HYDRATED))
        assertFalse(HydrationGate.allows(Methods.SystemHydrateMain.name, HydrationState.HYDRATED))
    }

    @Test
    fun appReadyAcceptsOnlyTheRecoveryHandshake() {
        assertTrue(HydrationGate.allows(Methods.SystemPolicy.name, HydrationState.APP_READY))
        assertTrue(HydrationGate.allows(Methods.SystemPolicyV2.name, HydrationState.APP_READY))
        assertTrue(HydrationGate.allows(Methods.MdmOwnedWrite.name, HydrationState.APP_READY))
        assertTrue(HydrationGate.allows(Methods.SystemHydrateApps.name, HydrationState.APP_READY))
        assertTrue(HydrationGate.allows(Methods.SystemHydrateComplete.name, HydrationState.APP_READY))
        assertTrue(HydrationGate.allows(Methods.SystemHydrateApply.name, HydrationState.APP_READY))
        assertFalse(HydrationGate.allows(Methods.SystemDehydrate.name, HydrationState.APP_READY))
        assertFalse(HydrationGate.allows(Methods.MdmRowWrite.name, HydrationState.APP_READY))
        assertTrue(HydrationGate.allows(Methods.SystemHydrateMain.name, HydrationState.APP_READY))
    }

    @Test
    fun notHydratedKeepsOnlyStatusStopDehydrateAndHydrateMain() {
        val allowed =
            listOf(
                Methods.SystemHello.name,
                Methods.SystemStatus.name,
                Methods.SystemHydration.name,
                Methods.SystemStop.name,
                Methods.SystemDehydrate.name,
                Methods.SystemHydrateMain.name,
            )
        for (method in allowed) {
            assertTrue(method, HydrationGate.allows(method, HydrationState.NOT_HYDRATED))
        }
        assertFalse(HydrationGate.allows(Methods.SystemPolicy.name, HydrationState.NOT_HYDRATED))
        assertFalse(HydrationGate.allows(Methods.SystemPolicyV2.name, HydrationState.NOT_HYDRATED))
        assertFalse(HydrationGate.allows(Methods.SystemHydrateApps.name, HydrationState.NOT_HYDRATED))
        assertFalse(
            HydrationGate.allows(Methods.SystemHydrateComplete.name, HydrationState.NOT_HYDRATED),
        )
        assertFalse(HydrationGate.allows(Methods.SystemHydrateApply.name, HydrationState.NOT_HYDRATED))
        assertFalse(HydrationGate.allows(Methods.MdmOwnedWrite.name, HydrationState.NOT_HYDRATED))
    }

    @Test
    fun independentStreamsServeOnlyWhileHydrated() {
        assertTrue(HydrationGate.allowsAidl(HydrationState.HYDRATED))
        assertFalse(HydrationGate.allowsAidl(HydrationState.APP_READY))
        assertFalse(HydrationGate.allowsAidl(HydrationState.NOT_HYDRATED))
    }
}
