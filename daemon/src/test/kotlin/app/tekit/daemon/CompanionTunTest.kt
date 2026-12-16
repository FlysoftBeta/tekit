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
    fun takeReturnsANewDuplicateEachTimeAndKeepsTheHeldDescriptor() {
        val harness = Harness()
        val held = FakeDescriptor("tun")
        harness.store.offer(held)

        val first = requireNotNull(harness.store.take())
        val second = requireNotNull(harness.store.take())

        assertNotSame(held, first)
        assertNotSame(first, second)
        assertEquals("tun-dup", first.id)
        assertEquals("tun-dup", second.id)
        assertEquals(listOf("tun", "tun"), harness.duplicated)
        assertFalse(held.closed)
        assertTrue(harness.closed.isEmpty())
    }

    @Test
    fun offerClosesTheDescriptorItReplaces() {
        val harness = Harness()
        val first = FakeDescriptor("first")
        val second = FakeDescriptor("second")
        harness.store.offer(first)

        harness.store.offer(second)

        assertTrue(first.closed)
        assertEquals(listOf("first"), harness.closed)
        assertFalse(second.closed)
        assertEquals("second-dup", requireNotNull(harness.store.take()).id)
    }

    @Test
    fun offeringTheSameDescriptorAgainKeepsItOpen() {
        val harness = Harness()
        val held = FakeDescriptor("tun")
        harness.store.offer(held)

        harness.store.offer(held)

        assertFalse(held.closed)
        assertTrue(harness.closed.isEmpty())
        assertEquals("tun-dup", requireNotNull(harness.store.take()).id)
    }

    @Test
    fun withdrawClosesAndClearsTheHeldDescriptor() {
        val harness = Harness()
        val held = FakeDescriptor("tun")
        harness.store.offer(held)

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
        harness.store.offer(held)

        harness.store.close()
        harness.store.close()

        assertTrue(held.closed)
        assertEquals(listOf("tun"), harness.closed)
        assertNull(harness.store.take())
        assertTrue(harness.duplicated.isEmpty())
    }

    @Test
    fun offerAfterWithdrawHoldsTheNewDescriptor() {
        val harness = Harness()
        val first = FakeDescriptor("first")
        val second = FakeDescriptor("second")
        harness.store.offer(first)
        harness.store.withdraw()

        harness.store.offer(second)

        assertEquals(listOf("first"), harness.closed)
        assertEquals("second-dup", requireNotNull(harness.store.take()).id)
        assertFalse(second.closed)
    }

    @Test
    fun aFailedDuplicateLeavesTheHeldDescriptorInPlace() {
        val held = FakeDescriptor("tun")
        var failDuplicate = true
        val store = CompanionTun<FakeDescriptor>(
            duplicate = { descriptor ->
                if (failDuplicate) throw IllegalStateException("dup failed")
                FakeDescriptor("${descriptor.id}-dup")
            },
            closeDescriptor = { descriptor -> descriptor.closed = true },
        )
        store.offer(held)

        try {
            store.take()
            fail("take should have thrown")
        } catch (_: IllegalStateException) {
            // The duplicate failed; the held descriptor stays available.
        }
        failDuplicate = false

        assertEquals("tun-dup", requireNotNull(store.take()).id)
        assertFalse(held.closed)
    }
}
