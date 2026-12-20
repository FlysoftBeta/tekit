package app.tekit.vpn

import java.io.Closeable
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class CrossProfileVpnSessionTest {
    @Test
    fun uninstalledSessionHasNoCompanionTunChannelOrBackhaul() {
        assertNull(CrossProfileVpnSession.companionTunChannel)
        assertFalse(CrossProfileVpnSession.isForwarderBackhaulAvailable())
    }

    @Test
    fun requiresTheExpectedProfileAndAppIdInBothDirections() {
        val main = 10_245
        val work = 1_010_245
        assertTrue(matchesVpnProfilePeer(main, work, 10))
        assertTrue(matchesVpnProfilePeer(work, main, 0))
        assertFalse(matchesVpnProfilePeer(main, 1_110_245, 10))
        assertFalse(matchesVpnProfilePeer(main, 1_010_246, 10))
        assertFalse(matchesVpnProfilePeer(work, work, 10))
        assertFalse(matchesVpnProfilePeer(work, -1, 0))
        assertFalse(matchesVpnProfilePeer(work, 1_000, 0))
    }

    @Test
    fun requiresAValidManagedSourceUserSelectedByThePointer() {
        assertTrue(matchesVpnSource(10, { 10 }) { true })
        assertFalse(matchesVpnSource(10, { null }) { true })
        assertFalse(matchesVpnSource(10, { 0 }) { true })
        assertFalse(matchesVpnSource(10, { 11 }) { true })
        assertFalse(matchesVpnSource(0, { 0 }) { true })
        assertFalse(matchesVpnSource(-1, { -1 }) { true })
        assertFalse(matchesVpnSource(Int.MAX_VALUE, { Int.MAX_VALUE }) { true })
    }

    @Test
    fun reevaluatesTheSourcePointerAndAvailabilityForAnExistingGrant() {
        var pointer: Int? = 10
        var sourceAvailable = true
        fun canUseGrant() = matchesVpnSource(10, { pointer }) { sourceAvailable }

        assertTrue(canUseGrant())
        pointer = null
        assertFalse(canUseGrant())
        pointer = 11
        assertFalse(canUseGrant())
        pointer = 10
        assertTrue(canUseGrant())
        sourceAvailable = false
        assertFalse(canUseGrant())
        sourceAvailable = true
        assertTrue(canUseGrant())
    }

    @Test
    fun eitherSideCanLoseAndRecoverLocalAuthorityWithTheSameGrant() {
        var primaryAllowed = true
        var companionAllowed = true
        fun primaryAuthorized() = vpnSessionAuthorized({ primaryAllowed }) { true }
        fun companionAuthorized() = vpnSessionAuthorized({ companionAllowed }) { true }

        assertTrue(primaryAuthorized() && companionAuthorized())
        primaryAllowed = false
        assertFalse(primaryAuthorized())
        assertTrue(companionAuthorized())
        primaryAllowed = true
        companionAllowed = false
        assertTrue(primaryAuthorized())
        assertFalse(companionAuthorized())
        companionAllowed = true
        assertTrue(primaryAuthorized() && companionAuthorized())
    }

    @Test
    fun authorityFailureAndMissingPeerAccessBothDenySessionAuthorization() {
        assertFalse(vpnSessionAuthorized({ throw SecurityException("Management authority unavailable") }) { true })
        assertFalse(vpnSessionAuthorized({ true }) { false })
    }

    @Test
    fun primaryIntentRoundTripsAcrossTheWireAsThreeDistinctValues() {
        assertEquals(listOf(null, false, true), listOf(null, false, true).map {
            decodeVpnWanted(encodeVpnWanted(it))
        })
        assertEquals(3, listOf(null, false, true).map(::encodeVpnWanted).toSet().size)
    }

    @Test
    fun anUnrecognizedPrimaryIntentStaysUnknown() {
        assertNull(decodeVpnWanted(-2))
        assertNull(decodeVpnWanted(2))
    }

    @Test
    fun duplicateIsIndependentWhenPublicationDisconnects() {
        val published = PublishedTun<Descriptor>()
        val sessionCopy = Descriptor()
        val readerCopy = Descriptor()
        published.publish("session/offer") { sessionCopy }
        val reader = checkNotNull(published.copy {
            assertSame(sessionCopy, it)
            readerCopy
        })

        published.clear()
        published.clear()

        assertEquals("session/offer", reader.token)
        assertEquals(1, sessionCopy.closes)
        assertEquals(0, reader.descriptor.closes)
        assertNull(published.copy { error("No disconnected lease should be copied") })
        reader.descriptor.close()
        assertEquals(1, readerCopy.closes)
    }

    @Test
    fun replacementClosesTheOldPublicationAndFailedDupPreservesIt() {
        val published = PublishedTun<Descriptor>()
        val first = Descriptor()
        val second = Descriptor()
        published.publish("first") { first }
        published.publish("first") { error("Same token must retain ownership") }
        assertThrows(IOException::class.java) {
            published.publish("second") { throw IOException("dup failed") }
        }
        assertEquals(0, first.closes)

        published.publish("second") { second }

        assertEquals(1, first.closes)
        assertEquals("second", published.copy { Descriptor() }?.token)
        published.clear()
        assertEquals(1, second.closes)
    }

    private class Descriptor : Closeable {
        var closes = 0
        override fun close() {
            closes++
        }
    }
}
