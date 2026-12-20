package app.tekit.sharing

import app.tekit.state.SharedPrimaryPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileStatusContractTest {
    @Test
    fun `confirmed sharing stays active after the pairing window until the grant is revoked`() {
        val confirmed = OutgoingStatusGrant("current", 150_000L, confirmed = true)

        assertTrue(confirmed.acceptsQuery(200_000L))
        assertEquals(PrimarySharingView.Shared, confirmed.view(200_000L, hasGrant = true))
        assertEquals(PrimarySharingView.Inactive, confirmed.view(200_000L, hasGrant = false))
        assertFalse(confirmed.canDiscard("current"))
    }

    @Test
    fun `a pending attempt blocks overlapping pairing and expires without an authorized query`() {
        val pending = OutgoingStatusGrant("current", 150_000L, confirmed = false)

        assertEquals(PrimarySharingView.Pending, pending.view(100_000L, hasGrant = true))
        assertTrue(pending.acceptsQuery(149_999L))
        assertFalse(pending.acceptsQuery(150_000L))
        assertFalse(pending.acceptsQuery(20_000L))
        assertEquals(PrimarySharingView.Inactive, pending.view(150_000L, hasGrant = true))
    }

    @Test
    fun `a canceled or failed activity result can discard only its matching pending attempt`() {
        val pending = OutgoingStatusGrant("current", 150_000L, confirmed = false)
        assertTrue(pending.canDiscard("current"))
        assertFalse(pending.canDiscard("canceled-older-attempt"))
        assertFalse(pending.copy(confirmed = true).canDiscard("current"))
    }

    @Test
    fun `late activity results belong only to their original pairing request`() {
        val original = StatusPairingReceipt(1, "original")
        val next = StatusPairingReceipt(2, "next")

        assertEquals("original", original.tokenFor(1))
        assertEquals("next", next.tokenFor(2))
        assertNull(next.tokenFor(1))
    }

    @Test
    fun `a late companion query cannot complete after revocation or replacement`() {
        val original = IncomingStatusApproval("original")
        val next = IncomingStatusApproval("next")

        fun canComplete(current: IncomingStatusApproval?, recordedUri: String?) = original.canComplete(
            current = current,
            recordedUri = recordedUri,
            verifyGrant = { error("No matching grant to verify") },
            stillAccepting = { true },
        )

        assertTrue(original.canComplete(original, "original", verifyGrant = { true }, stillAccepting = { true }))
        assertFalse(canComplete(null, null))
        assertFalse(canComplete(next, "next"))
        assertFalse(canComplete(IncomingStatusApproval("original"), "original"))
        assertFalse(canComplete(original, "next"))
    }

    @Test
    fun `failed Android revocation blocks reads and keeps the grant for retry`() {
        val active = OutgoingStatusGrant("current", 150_000L, confirmed = true)
        var record: OutgoingStatusGrant? = active
        var releaseFails = true
        fun revoke() = statusOperation(false) {
            revokeStatusGrant(
                blockReads = {
                    record = checkNotNull(record).copy(deadlineMs = Long.MIN_VALUE, confirmed = false)
                    true
                },
                release = {
                    assertEquals(active.token, record?.token)
                    assertFalse(checkNotNull(record).acceptsQuery(100_000L))
                    if (releaseFails) throw SecurityException("Cannot release URI grant")
                },
                clearRecord = {
                    record = null
                    true
                },
            )
        }

        assertFalse(revoke())
        assertEquals(active.token, record?.token)
        assertFalse(checkNotNull(record).acceptsQuery(100_000L))

        releaseFails = false
        assertTrue(revoke())
        assertNull(record)
    }

    @Test
    fun `revocation keeps its grant when blocking reads cannot be saved`() {
        assertFalse(revokeStatusGrant(
            blockReads = { false },
            release = { error("Reads may still be enabled") },
            clearRecord = { error("The grant has not been released") },
        ))
    }

    @Test
    fun `only the same app ID in the expected separate user can query`() {
        assertTrue(matchesStatusPeer(1_010_123, 10_123, 0))
        assertFalse(matchesStatusPeer(1_010_123, 10_124, 0))
        assertFalse(matchesStatusPeer(1_010_123, 1_110_123, 0))
        assertFalse(matchesStatusPeer(10_123, 10_123, 0))
        assertFalse(matchesStatusPeer(1_010_123, -1, 0))
    }

    @Test
    fun `the local companion call requires the exact Main User UID`() {
        assertTrue(matchesLocalCompanionStatusCaller(10_123, 10_123))
        assertFalse(matchesLocalCompanionStatusCaller(10_123, 1_010_123))
        assertFalse(matchesLocalCompanionStatusCaller(10_123, 10_124))
        assertFalse(matchesLocalCompanionStatusCaller(1_010_123, 1_010_123))
        assertFalse(matchesLocalCompanionStatusCaller(-1, -1))
    }

    @Test
    fun `preferences path identifies exactly one managed user and grant`() {
        val token = "c9c4806a-0cea-4070-b79f-e7beced9d577"
        assertEquals(StatusGrant(10, token), parseStatusGrantPath("/preferences/10/$token"))
        assertNull(parseStatusGrantPath("/preferences/10"))
        assertNull(parseStatusGrantPath("/preferences/0/$token"))
        assertNull(parseStatusGrantPath("/preferences/010/$token"))
        assertNull(parseStatusGrantPath("/preferences/99999/$token"))
        assertNull(parseStatusGrantPath("/preferences/10/$token/"))
        assertNull(parseStatusGrantPath("/preferences/10/%63${token.drop(1)}"))
        assertNull(parseStatusGrantPath("/connect/10/$token"))
    }

    @Test
    fun `status has two explicit boolean values`() {
        assertEquals(SharedPrimaryPreferences(true, false), decodeStatusValues(1, 0))
        assertEquals(SharedPrimaryPreferences(false, true), decodeStatusValues(0, 1))
        assertNull(decodeStatusValues(-1, 1))
        assertNull(decodeStatusValues(0, 2))
        assertNull(decodeStatusValues(0, 4_294_967_297L))
    }

    @Test
    fun `status array preserves both fields and rejects incomplete or malformed replies`() {
        val preferences = SharedPrimaryPreferences(true, false)
        assertEquals(preferences, decodeStatusValues(preferences.encodeStatusValues()))
        assertEquals(SharedPrimaryPreferences(false, true), decodeStatusValues(longArrayOf(0, 1)))
        assertNull(decodeStatusValues(longArrayOf()))
        assertNull(decodeStatusValues(longArrayOf(0)))
        assertNull(decodeStatusValues(longArrayOf(0, 1, 0)))
        assertNull(decodeStatusValues(longArrayOf(0, 2)))
    }
}
