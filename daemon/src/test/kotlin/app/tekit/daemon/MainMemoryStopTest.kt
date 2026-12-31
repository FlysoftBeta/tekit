package app.tekit.daemon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MainMemoryStopTest {
    @Test
    fun correlatesRootLmkWithTheSystemServersOwnStopOfMain() {
        val events = MainMemoryStop(1_000)
        assertNull(events.accept(kill("1.010")))
        val stop = events.accept(stop("1.014", caller = 3573))
        assertEquals(MainMemoryStop.Stop(1_014, 10370, MainMemoryStop.Cause.LMK), stop)
    }

    @Test
    fun acceptsNamedUidsInTheC8LogcatFormat() {
        val events = MainMemoryStop(1_000)
        assertNull(events.accept(kill("1.010").replace(" 0 3451", "  root  3451")))
        assertEquals(MainMemoryStop.Cause.LMK, events.accept(stop("1.014", caller = 3573))?.cause)

        events.accept(kill("1.020").replace(" 0 3451", "  root  3451"))
        val system = stop("1.024", caller = 3573).replace(" 1000 3573", "  system  3573")
        assertEquals(MainMemoryStop.Cause.LMK, events.accept(system)?.cause)
    }

    @Test
    fun identifiesLauncherAutoCleanupWithItsCallerUid() {
        val events = MainMemoryStop(1_000)
        events.accept("1.011000 10060 4034 13606 D Iflytek_lzchen3: auto clean apk pkg= app.tekit")
        val stop = events.accept(stop("1.015", caller = 4034))
        assertEquals(MainMemoryStop.Stop(1_015, 10370, MainMemoryStop.Cause.LAUNCHER_CLEANUP, 10060), stop)
    }

    @Test
    fun ordinaryForceStopAndAmKillDoNotAuthorizeRecovery() {
        val events = MainMemoryStop(1_000)
        events.accept(kill("1.010"))
        assertNull(events.accept("1.011000 1000 3573 8 I am_kill: [0,9274,app.tekit,200,stop app.tekit]"))
        assertNull(events.accept(stop("1.014", caller = 12345))?.cause)
        assertNull(events.accept(stop("1.016", caller = 3573))?.cause)
    }

    @Test
    fun rejectsOtherUsersSubprocessesAndStaleOrUntrustedEvidence() {
        val events = MainMemoryStop(1_000)
        events.accept(kill("0.999"))
        events.accept(kill("1.011").replace(" 0 3451", " 10381 3451"))
        events.accept(kill("1.012").replace("'app.tekit'", "'app.tekit:documents'"))
        assertNull(events.accept(stop("1.014", caller = 3573))?.cause)
        events.accept(kill("1.015"))
        assertNull(events.accept(stop("1.016", caller = 3573).replace("user=0", "user=10")))
        assertNull(events.accept(stop("1.200", caller = 3573))?.cause)
    }

    private fun kill(time: String) =
        "${time}000 0 3451 3451 I lowmemorykiller: Kill 'app.tekit' (9274), uid 10370, oom_adj 904 to free 65964kB"

    private fun stop(time: String, caller: Int) =
        "${time}000 1000 3573 3973 I ActivityManager: Force stopping app.tekit appid=10370 user=0: from pid $caller"
}
