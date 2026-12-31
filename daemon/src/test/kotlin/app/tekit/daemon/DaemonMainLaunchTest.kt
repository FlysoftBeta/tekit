package app.tekit.daemon

import org.junit.Assert.assertEquals
import org.junit.Test

class DaemonMainLaunchTest {
    @Test
    fun companionActivationParsesBothStagesWithTheSameArguments() {
        val entry = DaemonMain.parseEntry(arrayOf("--replace", "--jump-engineermode", "--open-companion"))
        assertEquals(DaemonMain.Entry(replace = true, jumpEngineerMode = true, openCompanion = true), entry)
        assertEquals(DaemonMain.Entry(replace = true), DaemonMain.parseEntry(arrayOf("--replace")))
    }

    @Test
    fun onlyTheSystemUidInUserZeroRunsTheDaemon() {
        assertEquals(LaunchDecision.RUN, launchDecision(1000, jumpEngineerMode = false))
        assertEquals(LaunchDecision.RUN, launchDecision(1000, jumpEngineerMode = true))
    }

    @Test
    fun anotherUsersSystemUidJumpsOnlyWithTheFlag() {
        assertEquals(LaunchDecision.JUMP, launchDecision(1_001_000, jumpEngineerMode = true))
        assertEquals(LaunchDecision.JUMP, launchDecision(100_000 * 11 + 1000, jumpEngineerMode = true))
        assertEquals(LaunchDecision.REFUSE, launchDecision(1_001_000, jumpEngineerMode = false))
        assertEquals(LaunchDecision.REFUSE, launchDecision(100_000 * 11 + 1000, jumpEngineerMode = false))
    }

    @Test
    fun everyOtherUidIsRefusedEvenWithTheJumpFlag() {
        assertEquals(LaunchDecision.REFUSE, launchDecision(0, jumpEngineerMode = true))
        assertEquals(LaunchDecision.REFUSE, launchDecision(1001, jumpEngineerMode = true))
        assertEquals(LaunchDecision.REFUSE, launchDecision(100_000, jumpEngineerMode = true))
        assertEquals(LaunchDecision.REFUSE, launchDecision(10_000, jumpEngineerMode = true))
        assertEquals(LaunchDecision.REFUSE, launchDecision(-1, jumpEngineerMode = true))
    }
}
