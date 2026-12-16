package app.tekit.daemon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CompanionTunTest {
    private class FakeDescriptor(val id: String) {
        var closed = false
    }

    private class Harness {
        val closed = mutableListOf<String>()
        val duplicated = mutableListOf<String>()
        val store = CompanionTun<FakeDescriptor>(
            duplicate = { descriptor ->
                duplicated += descriptor.id
                FakeDescriptor("${descriptor.id}-dup")
            },
            closeDescriptor = { descriptor ->
                descriptor.closed = true
                closed += descriptor.id
            },
        )
    }

    @Test
    fun takeReturnsNullBeforeAnyOffer() {
        val harness = Harness()

        assertNull(harness.store.take())
        assertTrue(harness.closed.isEmpty())
        assertTrue(harness.duplicated.isEmpty())
    }

    @Test
    fun takeReturnsANewDuplicateAndTheHeldTokenEachTime() {
        val harness = Harness()
        val held = FakeDescriptor("tun")
        harness.store.offer(held, "token-a")

        val first = requireNotNull(harness.store.take())
        val second = requireNotNull(harness.store.take())

        assertNotSame(held, first.tun)
        assertNotSame(first.tun, second.tun)
        assertEquals("tun-dup", first.tun.id)
        assertEquals("tun-dup", second.tun.id)
        assertEquals("token-a", first.token)
        assertEquals("token-a", second.token)
        assertEquals(listOf("tun", "tun"), harness.duplicated)
        assertFalse(held.closed)
        assertTrue(harness.closed.isEmpty())
    }

    @Test
    fun offerWithANewTokenClosesTheDescriptorItReplaces() {
        val harness = Harness()
        val first = FakeDescriptor("first")
        val second = FakeDescriptor("second")
        harness.store.offer(first, "token-a")

        harness.store.offer(second, "token-b")

        assertTrue(first.closed)
        assertEquals(listOf("first"), harness.closed)
        assertFalse(second.closed)
        val taken = requireNotNull(harness.store.take())
        assertEquals("second-dup", taken.tun.id)
        assertEquals("token-b", taken.token)
    }

    @Test
    fun offerWithTheHeldTokenClosesTheReceivedDescriptorAndKeepsTheHeldOne() {
        val harness = Harness()
        val held = FakeDescriptor("tun")
        val resent = FakeDescriptor("tun-resent")
        harness.store.offer(held, "token-a")

        harness.store.offer(resent, "token-a")

        assertTrue(resent.closed)
        assertEquals(listOf("tun-resent"), harness.closed)
        assertFalse(held.closed)
        val taken = requireNotNull(harness.store.take())
        assertEquals("tun-dup", taken.tun.id)
        assertEquals("token-a", taken.token)
        assertEquals(listOf("tun"), harness.duplicated)
    }

    @Test
    fun offeringTheHeldDescriptorAgainKeepsItOpen() {
        val harness = Harness()
        val held = FakeDescriptor("tun")
        harness.store.offer(held, "token-a")

        harness.store.offer(held, "token-a")

        assertFalse(held.closed)
        assertTrue(harness.closed.isEmpty())
        val taken = requireNotNull(harness.store.take())
        assertEquals("tun-dup", taken.tun.id)
        assertEquals("token-a", taken.token)
    }

    @Test
    fun withdrawClosesAndClearsTheHeldDescriptorAndToken() {
        val harness = Harness()
        val held = FakeDescriptor("tun")
        harness.store.offer(held, "token-a")

        harness.store.withdraw()

        assertTrue(held.closed)
        assertEquals(listOf("tun"), harness.closed)
        assertNull(harness.store.take())
        harness.store.withdraw()
        assertEquals(listOf("tun"), harness.closed)
    }

    @Test
    fun closeReleasesTheHeldDescriptorOnce() {
        val harness = Harness()
        val held = FakeDescriptor("tun")
        harness.store.offer(held, "token-a")

        harness.store.close()
        harness.store.close()

        assertTrue(held.closed)
        assertEquals(listOf("tun"), harness.closed)
        assertNull(harness.store.take())
        assertTrue(harness.duplicated.isEmpty())
    }

    @Test
    fun offerAfterWithdrawHoldsTheNewDescriptorAndToken() {
        val harness = Harness()
        val first = FakeDescriptor("first")
        val second = FakeDescriptor("second")
        harness.store.offer(first, "token-a")
        harness.store.withdraw()

        harness.store.offer(second, "token-b")

        assertEquals(listOf("first"), harness.closed)
        val taken = requireNotNull(harness.store.take())
        assertEquals("second-dup", taken.tun.id)
        assertEquals("token-b", taken.token)
        assertFalse(second.closed)
    }

    @Test
    fun aFailedDuplicateLeavesTheHeldDescriptorAndTokenInPlace() {
        val held = FakeDescriptor("tun")
        var failDuplicate = true
        val store = CompanionTun<FakeDescriptor>(
            duplicate = { descriptor ->
                if (failDuplicate) throw IllegalStateException("dup failed")
                FakeDescriptor("${descriptor.id}-dup")
            },
            closeDescriptor = { descriptor -> descriptor.closed = true },
        )
        store.offer(held, "token-a")

        try {
            store.take()
            fail("take should have thrown")
        } catch (_: IllegalStateException) {
            // The duplicate failed; the held descriptor and token stay available.
        }
        failDuplicate = false

        val taken = requireNotNull(store.take())
        assertEquals("tun-dup", taken.tun.id)
        assertEquals("token-a", taken.token)
        assertFalse(held.closed)
    }
}
