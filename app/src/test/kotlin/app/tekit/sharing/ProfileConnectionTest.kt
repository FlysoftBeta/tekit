package app.tekit.sharing

import app.tekit.vpn.VpnProcessMode
import java.io.Closeable
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun primaryMonitorExpiresThePeerWhileItsGrantReadIsBlocked() = runTest {
        val original = ProfileSyncDeadline(0L)
        var peer: ProfileSyncDeadline? = original
        val grantChecks = mutableListOf<ProfileSyncDeadline>()
        val blockedGrantRead = CompletableDeferred<Unit>()
        backgroundScope.launch {
            monitorPrimaryProfile(
                localPeer = {
                    peer = peer?.takeIf { it.isFresh(testScheduler.currentTime) }
                    peer
                },
                checkGrant = {
                    grantChecks += it
                    if (it === original) blockedGrantRead.await()
                },
            )
        }

        advanceTimeBy(5_999)
        runCurrent()
        assertSame(original, peer)
        assertEquals(listOf(original), grantChecks)

        advanceTimeBy(1)
        runCurrent()
        assertNull(peer)

        val replacement = ProfileSyncDeadline(testScheduler.currentTime)
        peer = replacement
        advanceTimeBy(PROFILE_REFRESH_INTERVAL_MS)
        runCurrent()
        assertEquals(listOf(original), grantChecks)

        blockedGrantRead.complete(Unit)
        runCurrent()
        advanceTimeBy(PROFILE_REFRESH_INTERVAL_MS)
        runCurrent()
        assertEquals(listOf(original, replacement), grantChecks)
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

    @Test
    fun ownerLookupRequiresTheExactPublishedTunAcrossSessionRotation() {
        var lookupCount = 0
        val published = PublishedTun<Descriptor, Descriptor>(
            openOwnerLookup = { Descriptor().also { lookupCount++ } },
            closeOwnerLookup = Descriptor::close,
        )
        val firstToken = "first-session/tun"
        val replacementToken = "next-session/tun"
        published.publish(firstToken, ::Descriptor)

        assertNull(published.publicationFor("first-session/other-tun")?.ownerLookup())
        assertNull(published.publicationFor(replacementToken)?.ownerLookup())
        assertEquals(0, lookupCount)
        val firstPublication = checkNotNull(published.publicationFor(firstToken))
        val firstLookup = checkNotNull(firstPublication.ownerLookup())

        published.publish(replacementToken, ::Descriptor)?.close()

        assertNull(published.publicationFor(firstToken)?.ownerLookup())
        assertEquals(1, lookupCount)
        assertEquals(1, firstLookup.closes)
        assertNull(firstPublication.ownerLookup())
        val replacementLookup = checkNotNull(published.publicationFor(replacementToken)?.ownerLookup())
        assertNotSame(firstLookup, replacementLookup)
        assertEquals(2, lookupCount)
        published.withdraw()?.close()
    }

    @Test
    fun acknowledgmentRenewsThePublicationDeadlineAndTimeoutDelaysItsEndpoint() {
        val lease = PublishedTun<Descriptor, Descriptor>(::Descriptor, Descriptor::close)
        val descriptor = Descriptor()
        assertTrue(lease.offer("session/tun", CORE_READY, 0L) { descriptor }.accepted)
        val lookup = checkNotNull(lease.publication?.ownerLookup())

        assertTrue(lease.offer("session/tun", "session/tun", 10_000L) { error("Duplicate offer") }.accepted)
        assertTrue(lease.offer("session/tun", CORE_READY, 19_999L) { error("Duplicate offer") }.accepted)
        val expired = lease.offer("session/tun", CORE_READY, 20_000L) { error("Expired offer") }
        assertFalse(expired.accepted)
        assertNull(lease.publication)
        assertNull(lease.withdraw("session/tun"))
        assertFalse(lease.canOffer(34_999L))
        assertTrue(lease.canOffer(35_000L))

        val replacement = PublishedTun<Descriptor, Descriptor>(::Descriptor, Descriptor::close)
        val replacementDescriptor = Descriptor()
        assertTrue(replacement.canOffer(20_000L))
        assertTrue(replacement.offer("replacement/tun", CORE_READY, 20_000L) { replacementDescriptor }.accepted)
        checkNotNull(expired.withdrawn).close()
        assertEquals(1, descriptor.closes)
        assertEquals(1, lookup.closes)
        assertEquals(0, replacementDescriptor.closes)
        assertTrue(replacement.offer("replacement/tun", CORE_READY, 29_999L) { error("Duplicate offer") }.accepted)
        val replacementExpired = replacement.offer("replacement/tun", CORE_READY, 30_000L) { error("Expired offer") }
        assertFalse(replacementExpired.accepted)
        checkNotNull(replacementExpired.withdrawn).close()
    }

    @Test
    fun newTokenGetsItsOwnDeadlineAndOldTokenCannotWithdrawIt() {
        val lease = PublishedTun<Descriptor, Descriptor>(::Descriptor, Descriptor::close)
        val first = Descriptor()
        val second = Descriptor()
        assertTrue(lease.offer("first", CORE_READY, 0L) { first }.accepted)

        val replaced = lease.offer("second", CORE_READY, 10_000L) { second }
        assertTrue(replaced.accepted)
        checkNotNull(replaced.withdrawn).close()
        assertEquals(1, first.closes)
        assertNull(lease.withdraw("first"))
        assertTrue(lease.offer("second", CORE_READY, 19_999L) { error("Duplicate offer") }.accepted)
        assertEquals(0, second.closes)
        checkNotNull(lease.withdraw("second")).close()
        assertEquals(1, second.closes)
        assertNull(lease.publication)
    }

    private fun <T : Closeable, L : Any> PublishedTun<T, L>.publish(token: String, duplicate: () -> T): Closeable? {
        val result = offer(token, CORE_READY, 0L, duplicate)
        assertTrue(result.accepted)
        return result.withdrawn
    }

    private class Descriptor : Closeable {
        var closes = 0
        override fun close() {
            closes++
        }
    }
}
