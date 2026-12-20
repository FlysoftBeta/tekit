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
    fun vpnModeIsDisabledWithoutAnInstalledBackhaul() {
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

        val detached = checkNotNull(published.withdraw())
        assertNull(published.withdraw())
        detached.close()

        assertEquals("session/offer", reader.token)
        assertEquals(1, sessionCopy.closes)
        assertEquals(0, reader.descriptor.closes)
        assertNull(published.copy { error("No disconnected lease should be copied") })
        assertNull(detached.ownerLookup())
        reader.descriptor.close()
        assertEquals(1, readerCopy.closes)
    }

    @Test
    fun replacementClosesTheOldLookupAndFailedDupPreservesIt() {
        val published = PublishedTun<Descriptor, Descriptor>(::Descriptor, Descriptor::close)
        val first = Descriptor()
        val second = Descriptor()
        published.publish("first") { first }
        val firstPublication = checkNotNull(published.publication)
        val firstLookup = checkNotNull(firstPublication.ownerLookup())
        published.publish("first") { error("Same token must retain ownership") }
        assertThrows(IOException::class.java) {
            published.publish("second") { throw IOException("dup failed") }
        }
        assertEquals(0, first.closes)
        assertEquals(0, firstLookup.closes)
        assertSame(firstPublication, published.publication)
        assertSame(firstLookup, published.publication?.ownerLookup())

        val replaced = published.publish("second") { second }
        assertSame(firstPublication, replaced)
        replaced?.close()
        firstPublication.close()

        assertEquals(1, first.closes)
        assertEquals(1, firstLookup.closes)
        assertNull(firstPublication.ownerLookup())
        assertEquals("second", published.copy { Descriptor() }?.token)
        val secondPublication = checkNotNull(published.publication)
        val secondLookup = checkNotNull(secondPublication.ownerLookup())
        published.withdraw()?.close()
        assertNull(published.withdraw())
        assertEquals(1, second.closes)
        assertEquals(1, secondLookup.closes)
        assertNull(secondPublication.ownerLookup())

        published.publish("second", ::Descriptor)
        val resumedLookup = checkNotNull(published.publication?.ownerLookup())
        assertNotSame(secondLookup, resumedLookup)
        assertNotSame(secondPublication, published.publication)
        published.withdraw()?.close()
    }

    @Test
    fun failedDescriptorCloseStillReleasesTheOwnerLookupOnce() {
        val published = PublishedTun<Closeable, Descriptor>(::Descriptor, Descriptor::close)
        published.publish("offer") { Closeable { throw IOException("close failed") } }
        val publication = checkNotNull(published.publication)
        val lookup = checkNotNull(publication.ownerLookup())

        published.withdraw()?.close()
        assertNull(published.withdraw())

        assertEquals(1, lookup.closes)
        assertNull(published.token)
        assertNull(publication.ownerLookup())
    }

    @Test
    fun withdrawingAnUnusedPublicationDoesNotOpenAnOwnerLookup() {
        val published = PublishedTun<Descriptor, Descriptor>(
            openOwnerLookup = { error("Owner lookup requires a request") },
            closeOwnerLookup = { error("No lookup was opened") },
        )
        published.publish("offer", ::Descriptor)
        published.withdraw()?.close()
    }

    private class Descriptor : Closeable {
        var closes = 0
        override fun close() {
            closes++
        }
    }
}
