package app.tekit.primary.update

import app.tekit.primary.PrimaryState
import app.tekit.protocol.UpdatePhase
import app.tekit.state.AppState
import app.tekit.state.AppStateStore
import app.tekit.state.UpdateState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UpdateRecoveryTest {
    @get:Rule val temp = TemporaryFolder()

    private val startedAt = 1_000L

    @Test
    fun theInstalledTargetCompletesAnOpenInstall() {
        val settled =
            UpdateRecovery.settle(
                current = UpdateState(UpdatePhase.INSTALLING, 56, "abc", startedAt),
                installedVersionCode = 56,
                now = startedAt + 1,
            )

        assertEquals(UpdatePhase.COMPLETE, settled?.phase)
        assertNull(settled?.detail)
    }

    @Test
    fun aRetrySavedDuringTheVersionReadKeepsItsOwnRecord() = runBlocking {
        val first = UpdateState(UpdatePhase.INSTALLING, 56, "abc", startedAt)
        val retry = first.copy(startedAt = startedAt + 1)
        val store = AppStateStore(temp.root.resolve(AppStateStore.FILE_NAME))
        store.loadOrSeed(AppState(update = first))
        var published = AppState()
        val record = PrimaryState(
            store = store,
            scope = this,
            readPublished = { published },
            publish = { next, _ -> published = next },
            reportError = { error(it) },
        )
        record.start { assertTrue(it) }
        record.awaitLoad()

        val recovery = UpdateRecovery(
            record = record,
            scope = this,
            installedVersionCode = {
                record.persist { it.copy(update = retry) }
                first.targetVersionCode
            },
            publish = { error("unexpected recovery result: $it") },
            reportError = { error(it) },
        )
        recovery.recover()

        assertEquals(retry, published.update)
        assertEquals(retry, store.loadOrSeed(AppState()).state.update)
    }

    @Test
    fun aYoungOpenInstallStaysOpen() {
        assertNull(
            UpdateRecovery.settle(
                current = UpdateState(UpdatePhase.INSTALLING, 56, "abc", startedAt),
                installedVersionCode = 55,
                now = startedAt + 1,
            ),
        )
    }

    @Test
    fun anOpenInstallPastTheGraceDeadlineFailsWithAReason() {
        val settled =
            UpdateRecovery.settle(
                current = UpdateState(UpdatePhase.INSTALLING, 56, "abc", startedAt),
                installedVersionCode = 55,
                now = startedAt + UpdateRecovery.SETTLE_GRACE_MS,
            )

        assertEquals(UpdatePhase.FAILED, settled?.phase)
        val detail = requireNotNull(settled).detail
        assertTrue(detail != null && detail.contains("55"))
        assertTrue(detail != null && detail.contains("56"))
    }

    @Test
    fun theGraceCoversTheDaemonInstallTimeout() {
        assertTrue(UpdateRecovery.SETTLE_GRACE_MS >= SelfUpdate.TOTAL_TIMEOUT_MS)
        assertTrue(
            SelfUpdate.TOTAL_TIMEOUT_MS >=
                SelfUpdate.DEFAULT_TIMEOUT_MS * SelfUpdate.INSTALL_COUNT,
        )
    }

    @Test
    fun aMainOnlyUpdateStaysOpenUntilTheManagedAppReportsTheTarget() {
        val current = UpdateState(UpdatePhase.INSTALLING, 56, "abc", startedAt)

        assertNull(
            UpdateRecovery.settle(
                current = current,
                installedVersionCode = 55,
                now = startedAt + UpdateRecovery.SETTLE_GRACE_MS - 1,
            ),
        )
        val settled =
            UpdateRecovery.settle(
                current = current,
                installedVersionCode = 55,
                now = startedAt + UpdateRecovery.SETTLE_GRACE_MS,
            )
        assertEquals(UpdatePhase.FAILED, settled?.phase)
    }

    @Test
    fun anInstalledRecordCompletes() {
        val settled =
            UpdateRecovery.settle(
                current = UpdateState(UpdatePhase.INSTALLED, 56, "abc", startedAt),
                installedVersionCode = 56,
                now = startedAt,
            )

        assertEquals(UpdatePhase.COMPLETE, settled?.phase)
    }

    @Test
    fun aLateSuccessCorrectsAPrematureFailure() {
        val settled =
            UpdateRecovery.settle(
                current = UpdateState(UpdatePhase.FAILED, 56, "abc", startedAt, "timeout"),
                installedVersionCode = 56,
                now = startedAt + 1,
            )

        assertEquals(UpdatePhase.COMPLETE, settled?.phase)
        assertNull(settled?.detail)
    }

    @Test
    fun settledRecordsStayAsTheyAre() {
        assertNull(
            UpdateRecovery.settle(UpdateState(), installedVersionCode = 55, now = startedAt),
        )
        assertNull(
            UpdateRecovery.settle(
                UpdateState(UpdatePhase.COMPLETE, 56, "abc", startedAt),
                installedVersionCode = 55,
                now = startedAt,
            ),
        )
        assertNull(
            UpdateRecovery.settle(
                UpdateState(UpdatePhase.FAILED, 56, "abc", startedAt, "timeout"),
                installedVersionCode = 55,
                now = startedAt,
            ),
        )
    }
}
