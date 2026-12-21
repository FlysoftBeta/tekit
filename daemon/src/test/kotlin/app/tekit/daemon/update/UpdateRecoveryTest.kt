package app.tekit.daemon.update

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UpdateRecoveryTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun lateInstallationRecoversAcrossDaemonInstancesAndRetriesOnlyTheHandoff() {
        val fixture = Fixture()
        val baseline = fixture.baseline.path
        val replacement = fixture.candidate.path
        val executor = fixture.recovery(baseline)
        var installCalls = 0
        val flow = UpdateFlow(REQUEST, { fixture.installed }) { previous ->
            executor.begin(REQUEST, previous.sourceDir)
            installCalls++
            throw RpcException(ErrorCode.TIMEOUT, "Android did not report the install result")
        }

        assertEquals(ErrorCode.TIMEOUT, assertThrows(RpcException::class.java) { flow.run() }.code)
        assertTrue(executor.recover { fixture.installed })
        assertTrue(fixture.launches.isEmpty())
        assertEquals(ErrorCode.UNAVAILABLE, assertThrows(RpcException::class.java) { executor.requireIdle() }.code)

        fixture.installed = fixture.installed.copy(sourceDir = replacement)
        assertTrue(executor.recover { fixture.installed })
        assertEquals(listOf(replacement), fixture.launches)
        assertEquals(2, PendingUpdate.decode(checkNotNull(fixture.journal)).handoffsLeft)

        fixture.handoff = UpdateHandoff.YIELDED
        val resumed = fixture.recovery(baseline)
        assertFalse(resumed.recover { fixture.installed })
        assertEquals(listOf(replacement, replacement), fixture.launches)
        assertEquals(ErrorCode.UNAVAILABLE, assertThrows(RpcException::class.java) { resumed.requireIdle() }.code)

        val successor = fixture.recovery(replacement)
        assertFalse(successor.recover { fixture.installed })
        assertEquals(listOf(replacement, replacement), fixture.launches)
        assertEquals(1, installCalls)
        assertNull(fixture.journal)
        successor.requireIdle()
    }

    @Test
    fun expiresTheReadbackWindowWithoutLaunchingFromPreviousBytes() {
        val fixture = Fixture()
        val executor = fixture.recovery(fixture.baseline.path)
        fixture.baseline.writeText(TARGET_BYTES)
        executor.begin(REQUEST, fixture.baseline.path)
        fixture.time = PendingUpdate.decode(checkNotNull(fixture.journal)).readBackUntil

        assertFalse(executor.recover { fixture.installed })
        assertNull(fixture.journal)
        assertTrue(fixture.launches.isEmpty())
        assertEquals(1, fixture.errors.size)
    }

    @Test
    fun exhaustedHandoffBudgetSurvivesANewExecutor() {
        val fixture = Fixture()
        val executor = fixture.recovery(fixture.baseline.path)
        executor.begin(REQUEST, fixture.baseline.path)
        fixture.installed = fixture.installed.copy(sourceDir = fixture.candidate.path)
        val budget = PendingUpdate.decode(checkNotNull(fixture.journal)).handoffsLeft

        repeat(budget) { assertTrue(fixture.recovery(fixture.baseline.path).recover { fixture.installed }) }

        assertFalse(fixture.recovery(fixture.baseline.path).recover { fixture.installed })
        assertEquals(List(budget) { fixture.candidate.path }, fixture.launches)
        assertEquals(0, PendingUpdate.decode(checkNotNull(fixture.journal)).handoffsLeft)
        assertEquals(1, fixture.errors.size)
    }

    @Test
    fun waitsWithoutSpendingAttemptsThenRetriesWhenTheSuccessorExits() {
        val fixture = Fixture().apply { handoff = UpdateHandoff.LIVE_SUCCESSOR }
        val executor = fixture.recovery(fixture.baseline.path)
        executor.begin(REQUEST, fixture.baseline.path)
        fixture.installed = fixture.installed.copy(sourceDir = fixture.candidate.path)

        assertTrue(executor.recover { fixture.installed })
        val journalAfterLaunch = fixture.journal
        assertTrue(executor.recover { error("The first successor is still alive") })
        assertEquals(journalAfterLaunch, fixture.journal)
        assertEquals(listOf(fixture.candidate.path), fixture.launches)
        assertEquals(ErrorCode.UNAVAILABLE, assertThrows(RpcException::class.java) { executor.requireIdle() }.code)

        fixture.liveReplacement = false
        fixture.handoff = UpdateHandoff.YIELDED
        assertFalse(executor.recover { fixture.installed })
        assertEquals(List(2) { fixture.candidate.path }, fixture.launches)
        assertEquals(1, PendingUpdate.decode(checkNotNull(fixture.journal)).handoffsLeft)
    }

    @Test
    fun endsLiveSuccessorObservationAtTheDeadlineAndRetainsEvidence() {
        val fixture = Fixture().apply { handoff = UpdateHandoff.LIVE_SUCCESSOR }
        val executor = fixture.recovery(fixture.baseline.path)
        executor.begin(REQUEST, fixture.baseline.path)
        fixture.installed = fixture.installed.copy(sourceDir = fixture.candidate.path)
        assertTrue(executor.recover { fixture.installed })
        val journalAfterLaunch = checkNotNull(fixture.journal)
        fixture.time = PendingUpdate.decode(journalAfterLaunch).readBackUntil

        assertFalse(executor.recover { error("The first successor is still alive") })
        fixture.liveReplacement = false
        assertFalse(executor.recover { fixture.installed })
        assertEquals(listOf(fixture.candidate.path), fixture.launches)
        assertEquals(journalAfterLaunch, fixture.journal)
    }

    @Test
    fun retriesPackageAndApkReadsAfterAFailedHandoff() {
        val fixture = Fixture()
        val executor = fixture.recovery(fixture.baseline.path)
        executor.begin(REQUEST, fixture.baseline.path)
        fixture.installed = fixture.installed.copy(sourceDir = fixture.candidate.path)
        assertTrue(executor.recover { fixture.installed })
        val journalAfterLaunch = checkNotNull(fixture.journal)

        assertTrue(executor.recover { throw RpcException(ErrorCode.UNAVAILABLE, "PackageManager is restarting") })
        assertTrue(executor.recover { fixture.installed.copy(sourceDir = fixture.candidate.path + ".missing") })
        assertEquals(journalAfterLaunch, fixture.journal)
        assertEquals(listOf(fixture.candidate.path), fixture.launches)

        fixture.handoff = UpdateHandoff.YIELDED
        assertFalse(executor.recover { fixture.installed })
        assertEquals(List(2) { fixture.candidate.path }, fixture.launches)
    }

    @Test
    fun aFailedApkReadAtTheDeadlineDoesNotDiscardTheSuccessorsJournal() {
        val fixture = Fixture().apply { handoff = UpdateHandoff.YIELDED }
        val executor = fixture.recovery(fixture.baseline.path)
        executor.begin(REQUEST, fixture.baseline.path)
        fixture.installed = fixture.installed.copy(sourceDir = fixture.candidate.path)
        assertFalse(executor.recover { fixture.installed })
        val journalAfterLaunch = checkNotNull(fixture.journal)

        val unreadablePath = fixture.candidate.path + ".missing"
        val successor = fixture.recovery(unreadablePath)
        assertTrue(successor.recover { fixture.installed.copy(sourceDir = unreadablePath) })
        fixture.time = PendingUpdate.decode(journalAfterLaunch).readBackUntil
        assertFalse(successor.recover { fixture.installed.copy(sourceDir = unreadablePath) })
        assertEquals(journalAfterLaunch, fixture.journal)
    }

    @Test
    fun unverifiableJournalWriteStopsDispatch() {
        val executor = UpdateRecovery(
            userId = 10,
            read = { null },
            write = {},
            runningApkPath = null,
            hasLiveReplacement = { false },
            restart = { error("Cannot restart without a verified journal") },
            reportError = { error(it) },
        )

        assertEquals(
            ErrorCode.IO_ERROR,
            assertThrows(RpcException::class.java) { executor.begin(REQUEST, "/data/app/baseline/base.apk") }.code,
        )
    }

    private inner class Fixture {
        val baseline = folder.newFile("baseline.apk").apply { writeText("former-apk") }
        val candidate = folder.newFile("candidate.apk").apply { writeText(TARGET_BYTES) }
        var installed = InstalledUpdateApp(110, "tekit", SIGNATURE, baseline.path)
        var time = 10_000L
        var journal: String? = null
        var handoff = UpdateHandoff.FAILED
        var liveReplacement = false
        val launches = mutableListOf<String>()
        val errors = mutableListOf<String>()

        fun recovery(runningPath: String): UpdateRecovery = UpdateRecovery(
            userId = 10,
            read = { journal },
            write = { journal = it },
            runningApkPath = runningPath,
            hasLiveReplacement = { liveReplacement },
            restart = { path ->
                launches += path
                liveReplacement = handoff == UpdateHandoff.LIVE_SUCCESSOR
                handoff
            },
            reportError = { errors += it },
            now = { time },
        )
    }

    private companion object {
        const val TARGET_BYTES = "target-apk"
        const val SIGNATURE = "fedcba9876543210fedcba9876543210"
        val REQUEST = UpdateRequest(
            110, "tekit", SIGNATURE, "a837c69947a6a27ff563d5355f2e7dc3", TARGET_BYTES.length.toLong(), 120_000,
        )
    }
}
