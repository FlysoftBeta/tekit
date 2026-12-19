package app.tekit.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionTunPolicyTest {
    @Test
    fun attachesAnInitialLeaseWhenNoTokenIsAttached() {
        assertEquals(
            CompanionTunAction.Attach,
            companionTunAction(null, CompanionTunSample.Offered(TOKEN_A)),
        )
    }

    @Test
    fun discardsAnOfferWithTheSameTokenAsTheAttachedTun() {
        assertEquals(
            CompanionTunAction.Discard,
            companionTunAction(TOKEN_A, CompanionTunSample.Offered(TOKEN_A)),
        )
    }

    @Test
    fun replacesTheAttachedTunWhenTheOfferedTokenChanges() {
        assertEquals(
            CompanionTunAction.Replace,
            companionTunAction(TOKEN_A, CompanionTunSample.Offered(TOKEN_B)),
        )
    }

    @Test
    fun detachesTheAttachedTunWhenTheChannelReportsNone() {
        assertEquals(
            CompanionTunAction.Detach,
            companionTunAction(TOKEN_A, CompanionTunSample.Absent),
        )
    }

    @Test
    fun releasesAnAttachedLeaseWhenTheChannelIsUnavailable() {
        assertEquals(
            CompanionTunAction.Keep,
            companionTunAction(null, CompanionTunSample.Unavailable),
        )
        assertEquals(
            CompanionTunAction.Detach,
            companionTunAction(TOKEN_A, CompanionTunSample.Unavailable),
        )
    }

    @Test
    fun keepsNoSecondTunWhenNoneIsAttachedAndNoneIsOffered() {
        assertEquals(CompanionTunAction.Keep, companionTunAction(null, CompanionTunSample.Absent))
    }

    @Test
    fun coversEveryTokenCombination() {
        for (current in listOf<String?>(null, TOKEN_A, TOKEN_B)) {
            assertEquals(
                if (current == null) CompanionTunAction.Keep else CompanionTunAction.Detach,
                companionTunAction(current, CompanionTunSample.Absent),
            )
            assertEquals(
                if (current == null) CompanionTunAction.Keep else CompanionTunAction.Detach,
                companionTunAction(current, CompanionTunSample.Unavailable),
            )
            for (offered in listOf(TOKEN_A, TOKEN_B)) {
                val expected = when {
                    current == null -> CompanionTunAction.Attach
                    current == offered -> CompanionTunAction.Discard
                    else -> CompanionTunAction.Replace
                }
                assertEquals(
                    expected,
                    companionTunAction(current, CompanionTunSample.Offered(offered)),
                )
            }
        }
    }

    @Test
    fun forwarderHasABoundedWindowToReceiveAnAttachment() {
        val window = ForwarderAttachmentWindow(startedAt = 1_000, timeoutMs = 10_000)
        assertFalse(window.expired(now = 10_999, attached = false))
        assertTrue(window.expired(now = 11_000, attached = false))
    }

    @Test
    fun attachmentRenewsTheWindowAndLosingItStartsANewDeadline() {
        val window = ForwarderAttachmentWindow(startedAt = 0, timeoutMs = 10_000)
        assertFalse(window.expired(now = 9_000, attached = true))
        assertFalse(window.expired(now = 18_999, attached = false))
        assertTrue(window.expired(now = 19_000, attached = false))
    }

    @Test
    fun vpnDefaultsToDisabledUntilTheProcessChoosesItsMode() {
        assertEquals(VpnProcessMode.DISABLED, VpnProcessMode.current)
        assertFalse(VpnProcessMode.forwarder)
        try {
            VpnProcessMode.current = VpnProcessMode.CORE
            assertFalse(VpnProcessMode.forwarder)
            VpnProcessMode.current = VpnProcessMode.FORWARDER
            assertTrue(VpnProcessMode.forwarder)
        } finally {
            VpnProcessMode.current = VpnProcessMode.DISABLED
        }
    }

    @Test
    fun backoffGrowsAndStopsAtTheCap() {
        assertEquals(10_000L, nextBackoff(5_000L, 60_000L))
        assertEquals(60_000L, nextBackoff(40_000L, 60_000L))
        assertEquals(60_000L, nextBackoff(60_000L, 60_000L))
    }

    private companion object {
        const val TOKEN_A = "token-a"
        const val TOKEN_B = "token-b"
    }
}
