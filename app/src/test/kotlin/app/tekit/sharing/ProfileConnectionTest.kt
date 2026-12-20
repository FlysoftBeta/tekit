package app.tekit.sharing

import app.tekit.vpn.VpnProcessMode
import java.io.Closeable
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class ProfileConnectionTest {
    @Test
    fun uninstalledConnectionIsDisconnectedWithVpnDisabled() {
        assertNull(ProfileConnection.companionSessionId.value)
        assertEquals(VpnProcessMode.DISABLED, VpnProcessMode.current)
    }

    @Test
    fun requiresTheExpectedProfileAndAppIdInBothDirections() {
        val main = 10_245
        val work = 1_010_245
        assertTrue(matchesStatusPeer(main, work, 10))
        assertTrue(matchesStatusPeer(work, main, 0))
        assertFalse(matchesStatusPeer(main, 1_110_245, 10))
        assertFalse(matchesStatusPeer(main, 1_010_246, 10))
        assertFalse(matchesStatusPeer(work, work, 10))
        assertFalse(matchesStatusPeer(work, -1, 0))
        assertFalse(matchesStatusPeer(work, 1_000, 0))
    }

    @Test
    fun disconnectAndReconnectRequireTheCurrentBridgeConnectionForAnExistingPeer() {
        var activeConnection: String? = "first"
        fun canUsePeer(connectionId: String) = profileConnectionActive(connectionId) { activeConnection }

        assertTrue(canUsePeer("first"))
        activeConnection = null
        assertFalse(canUsePeer("first"))
        activeConnection = "second"
        assertFalse(canUsePeer("first"))
        assertTrue(canUsePeer("second"))
    }

    @Test
    fun reevaluatesLocalAuthorityForAnExistingPeer() {
        var allowed = true
        fun canUsePeer() = profileConnectionActive("connection") { "connection".takeIf { allowed } }

        assertTrue(canUsePeer())
        allowed = false
        assertFalse(canUsePeer())
        allowed = true
        assertTrue(canUsePeer())
    }

    @Test
    fun failureCheckingTheAuthorizedConnectionDeniesThePeer() {
        assertFalse(profileConnectionActive("connection") { throw SecurityException("Authority unavailable") })
    }

    @Test
    fun primaryPeerExpiresWhenACompanionSyncDoesNotComplete() {
        val deadline = ProfileSyncDeadline(1_000L)
        assertTrue(deadline.refresh(6_999L))
        assertTrue(deadline.isFresh(12_998L))
        assertFalse(deadline.isFresh(12_999L))
        assertFalse(deadline.refresh(12_999L))
        assertFalse(deadline.isFresh(13_000L))
    }

    @Test
    fun duplicateIsIndependentWhenPublicationDisconnects() {
        val published = PublishedTun<Descriptor, Descriptor>(::Descriptor, Descriptor::close)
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
        assertNull(published.ownerLookup())
        reader.descriptor.close()
        assertEquals(1, readerCopy.closes)
    }

    @Test
    fun replacementClosesTheOldLookupAndFailedDupPreservesIt() {
        val published = PublishedTun<Descriptor, Descriptor>(::Descriptor, Descriptor::close)
        val first = Descriptor()
        val second = Descriptor()
        published.publish("first") { first }
        val firstLookup = checkNotNull(published.ownerLookup())
        published.publish("first") { error("Same token must retain ownership") }
        assertThrows(IOException::class.java) {
            published.publish("second") { throw IOException("dup failed") }
        }
        assertEquals(0, first.closes)
        assertEquals(0, firstLookup.closes)
        assertSame(firstLookup, published.ownerLookup())

        published.publish("second") { second }

        assertEquals(1, first.closes)
        assertEquals(1, firstLookup.closes)
        assertFalse(published.ownsLookup(firstLookup))
        assertEquals("second", published.copy { Descriptor() }?.token)
        val secondLookup = checkNotNull(published.ownerLookup())
        assertTrue(published.ownsLookup(secondLookup))
        published.clear()
        published.clear()
        assertEquals(1, second.closes)
        assertEquals(1, secondLookup.closes)
        assertFalse(published.ownsLookup(secondLookup))

        published.publish("second", ::Descriptor)
        val resumedLookup = checkNotNull(published.ownerLookup())
        assertNotSame(secondLookup, resumedLookup)
        assertFalse(published.ownsLookup(secondLookup))
        published.clear()
    }

    @Test
    fun failedDescriptorCloseStillReleasesTheOwnerLookupOnce() {
        val published = PublishedTun<Closeable, Descriptor>(::Descriptor, Descriptor::close)
        published.publish("offer") { Closeable { throw IOException("close failed") } }
        val lookup = checkNotNull(published.ownerLookup())

        published.clear()
        published.clear()

        assertEquals(1, lookup.closes)
        assertNull(published.token)
        assertNull(published.ownerLookup())
    }

    @Test
    fun withdrawingAnUnusedPublicationDoesNotOpenAnOwnerLookup() {
        val published = PublishedTun<Descriptor, Descriptor>(
            openOwnerLookup = { error("Owner lookup requires a request") },
            closeOwnerLookup = { error("No lookup was opened") },
        )
        published.publish("offer", ::Descriptor)
        published.clear()
    }

    private class Descriptor : Closeable {
        var closes = 0
        override fun close() {
            closes++
        }
    }
}
