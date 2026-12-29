package app.tekit.daemon.system

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkKillLoopTest {
    @Test
    fun repeatsBothActionsUntilCancelledAndThenStops() = runBlocking {
        var dnsWrites = 0
        var kills = 0
        var resets = 0
        val loop = NetworkKillLoop(
            setPrivateDns = { dnsWrites++ },
            killMdmService = { kills++ },
            resetPrivateDns = { resets++ },
            intervalMs = 5,
            onFailure = { what, failure -> throw AssertionError("$what failed", failure) },
        )

        val job = loop.start(this)
        val deadline = System.nanoTime() + 2_000_000_000L
        while ((dnsWrites < 3 || kills < 3) && System.nanoTime() < deadline) {
            delay(5)
        }
        assertTrue("the loop did not repeat both actions", dnsWrites >= 3 && kills >= 3)

        loop.stop(job)
        val dnsWritesAtStop = dnsWrites
        val killsAtStop = kills
        delay(30)

        assertEquals(1, resets)
        assertEquals(dnsWritesAtStop, dnsWrites)
        assertEquals(killsAtStop, kills)
    }

    @Test
    fun oneFailingActionDoesNotStopTheOtherActionOrTheLoop() = runBlocking {
        var kills = 0
        val failures = mutableListOf<String>()
        val loop = NetworkKillLoop(
            setPrivateDns = { error("settings provider is gone") },
            killMdmService = { kills++ },
            intervalMs = 5,
            onFailure = { what, _ -> failures += what },
        )

        val job = loop.start(this)
        val deadline = System.nanoTime() + 2_000_000_000L
        while (kills < 3 && System.nanoTime() < deadline) {
            delay(5)
        }
        loop.stop(job)

        assertTrue("the kill did not keep running", kills >= 3)
        assertTrue("the DNS failure was not reported", failures.any { "DNS" in it })
    }
}
