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
        assertEquals(CrossProfileVpnState.Disconnected, CrossProfileVpnSession.state.value)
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
    fun disconnectAndReconnectRequireTheCurrentBridgeConnectionForAnExistingPeer() {
        var activeConnection: String? = "first"
        fun canUsePeer(connectionId: String) = vpnConnectionActive(connectionId, { true }) { activeConnection }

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
        fun canUsePeer() = vpnConnectionActive("connection", { allowed }) { "connection" }

        assertTrue(canUsePeer())
        allowed = false
        assertFalse(canUsePeer())
        allowed = true
        assertTrue(canUsePeer())
    }

    @Test
    fun failureCheckingAuthorityOrBridgeAccessDeniesThePeer() {
        assertFalse(vpnConnectionActive("connection", { throw SecurityException("Authority unavailable") }) {
            "connection"
        })
        assertFalse(vpnConnectionActive("connection", { true }) { throw SecurityException("Bridge unavailable") })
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
