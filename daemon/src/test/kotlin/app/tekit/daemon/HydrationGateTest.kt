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
    fun hydratingAcceptsOnlyTheRecoveryHandshake() {
        assertTrue(HydrationGate.allows(Methods.SystemPolicy.name, HydrationState.HYDRATING))
        assertTrue(HydrationGate.allows(Methods.MdmOwnedWrite.name, HydrationState.HYDRATING))
        assertTrue(
            HydrationGate.allows(Methods.SystemHydrateApps.name, HydrationState.HYDRATING),
        )
        assertTrue(
            HydrationGate.allows(Methods.SystemHydrateComplete.name, HydrationState.HYDRATING),
        )
        assertTrue(HydrationGate.allows(Methods.SystemHydrateApply.name, HydrationState.HYDRATING))
        assertFalse(HydrationGate.allows(Methods.SystemDehydrate.name, HydrationState.HYDRATING))
        assertFalse(HydrationGate.allows(Methods.MdmRowWrite.name, HydrationState.HYDRATING))
        assertTrue(HydrationGate.allows(Methods.SystemHydrateMain.name, HydrationState.HYDRATING))
    }

    @Test
    fun dehydratedKeepsOnlyStatusStopAndDehydrateRetry() {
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
            assertTrue(method, HydrationGate.allows(method, HydrationState.DEHYDRATED))
        }
        assertFalse(
            HydrationGate.allows(Methods.SystemPolicy.name, HydrationState.DEHYDRATED),
        )
        assertFalse(
            HydrationGate.allows(Methods.SystemDehydrate.name, HydrationState.DEHYDRATING),
        )
        assertFalse(HydrationGate.allows(Methods.SystemHydrateApply.name, HydrationState.DEHYDRATED))
        assertFalse(HydrationGate.allows(Methods.SystemHydrateApply.name, HydrationState.DEHYDRATING))
        assertFalse(HydrationGate.allows(Methods.SystemHydrateMain.name, HydrationState.DEHYDRATING))
    }

    @Test
    fun independentStreamsServeOnlyWhileHydrated() {
        assertTrue(HydrationGate.allowsAidl(HydrationState.HYDRATED))
        assertFalse(HydrationGate.allowsAidl(HydrationState.HYDRATING))
        assertFalse(HydrationGate.allowsAidl(HydrationState.DEHYDRATED))
    }
}
