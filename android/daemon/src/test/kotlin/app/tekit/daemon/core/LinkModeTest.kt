package app.tekit.daemon.core

import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkModeTest {
    private var launched = 0

    private fun launch(): Job {
        launched++
        return Job()
    }

    @Test
    fun `keep alive on an open link launches one keeper`() {
        val first = LinkMode.Open().keepAlive(::launch)
        val keeper = (first.next as LinkMode.Open).keeper
        assertTrue(keeper?.isActive == true)
        val second = first.next.keepAlive(::launch)
        assertSame(first.next, second.next)
        assertEquals(1, launched)
    }

    @Test
    fun `a dead keeper is replaced`() {
        val dead = Job().also { it.cancel() }
        val result = LinkMode.Open(dead).keepAlive(::launch)
        assertEquals(1, launched)
        assertTrue((result.next as LinkMode.Open).keeper !== dead)
    }

    @Test
    fun `suspend retires the keeper and resume brings it back`() {
        val open = LinkMode.Open().keepAlive(::launch).next as LinkMode.Open
        val suspended = open.suspend()
        assertSame(open.keeper, suspended.stop)
        assertTrue((suspended.next as LinkMode.Suspended).keep)
        val resumed = suspended.next.resume(::launch)
        assertEquals(2, launched)
        assertTrue((resumed.next as LinkMode.Open).keeper != null)
    }

    @Test
    fun `resume without a wanted keeper launches none`() {
        val suspended = LinkMode.Open().suspend().next
        assertEquals(false, (suspended as LinkMode.Suspended).keep)
        assertNull((suspended.resume(::launch).next as LinkMode.Open).keeper)
        assertEquals(0, launched)
    }

    @Test
    fun `keep alive while suspended is remembered`() {
        val suspended = LinkMode.Open().suspend().next
        val kept = suspended.keepAlive(::launch).next
        assertEquals(0, launched)
        assertTrue((kept as LinkMode.Suspended).keep)
    }

    @Test
    fun `resume only applies to a suspended link`() {
        val open = LinkMode.Open()
        assertSame(open, open.resume(::launch).next)
        assertSame(LinkMode.Closed, LinkMode.Closed.resume(::launch).next)
    }

    @Test
    fun `closed is final`() {
        val open = LinkMode.Open().keepAlive(::launch).next as LinkMode.Open
        val closed = open.close()
        assertSame(LinkMode.Closed, closed.next)
        assertSame(open.keeper, closed.stop)
        assertSame(LinkMode.Closed, LinkMode.Closed.suspend().next)
        assertSame(LinkMode.Closed, LinkMode.Closed.keepAlive(::launch).next)
        assertSame(LinkMode.Closed, LinkMode.Suspended(keep = true).close().next)
        assertEquals(1, launched)
    }
}
