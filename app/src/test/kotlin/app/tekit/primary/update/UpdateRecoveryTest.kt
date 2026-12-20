package app.tekit.primary.update

import app.tekit.primary.PrimaryState
import app.tekit.protocol.UpdatePhase
import app.tekit.state.AppState
import app.tekit.state.AppStateStore
import app.tekit.state.UpdateState
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UpdateRecoveryTest {
    @get:Rule val temp = TemporaryFolder()

    private val target = UpdateState(UpdatePhase.INSTALLING, 56, "900150983cd24fb0d6963f7d28e17f72", 1_000L)

    @Test
    fun theInstalledTargetCompletesAnOpenInstall() {
        val installed = installedApk("abc")

        val settled = recover(target) { installed }

        assertEquals(UpdatePhase.COMPLETE, settled.phase)
        assertNull(settled.detail)
    }

    @Test
    fun aRetrySavedDuringReadbackKeepsItsOwnRecord() {
        val installed = installedApk("abc")
        val retry = target.copy(startedAt = target.startedAt + 1)

        val settled = recover(target, publish = { error("unexpected recovery result: $it") }) { record ->
            record.persist { it.copy(update = retry) }
            installed
        }

        assertEquals(retry, settled)
    }

    @Test
    fun differentBytesAtTheTargetVersionKeepAYoungInstallOpen() {
        val installed = installedApk("def")
        val current = target.copy(startedAt = System.currentTimeMillis())

        assertEquals(current, recover(current) { installed })
    }

    @Test
    fun theDeadlineReportsDifferentBytesAtTheTargetVersion() {
        val installed = installedApk("def")

        val settled = recover(target) { installed }

        assertEquals(UpdatePhase.FAILED, settled.phase)
        assertEquals("更新超时：域内 Tekit 版本 56 的 APK 与更新包不一致", settled.detail)
    }

    @Test
    fun theDeadlineReportsAnUnreadableBaseApkAtTheTargetVersion() {
        val installed = UpdateRecovery.InstalledApk(target.targetVersionCode, temp.root.resolve("missing.apk"))

        val settled = recover(target) { installed }

        assertEquals(UpdatePhase.FAILED, settled.phase)
        assertEquals("更新超时：无法读取域内 Tekit 版本 56 的 APK", settled.detail)
    }

    @Test
    fun aMissingOrMalformedDigestCannotConfirmAnEqualVersion() {
        val installed = installedApk("abc")

        for (digest in listOf("", "abc")) {
            val settled = recover(target.copy(targetMd5 = digest)) { installed }

            assertEquals(UpdatePhase.FAILED, settled.phase)
            assertEquals("更新超时：更新记录缺少有效的 APK 校验值", settled.detail)
        }
    }

    @Test
    fun aLowerInstalledVersionStaysOpenUntilTheDeadline() {
        val installed = UpdateRecovery.InstalledApk(55, null)
        val current = target.copy(startedAt = System.currentTimeMillis())

        assertEquals(current, recover(current) { installed })
        val settled = recover(target) { installed }
        assertEquals(UpdatePhase.FAILED, settled.phase)
        assertEquals("更新超时：域内 Tekit 的已安装版本 55 低于目标版本 56", settled.detail)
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
    fun theDaemonReceiptCompletesWithoutReadingTheInstalledApk() {
        val settled = recover(target.copy(phase = UpdatePhase.INSTALLED)) {
            throw AssertionError("unexpected APK readback")
        }

        assertEquals(UpdatePhase.COMPLETE, settled.phase)
        assertNull(settled.detail)
    }

    @Test
    fun aLateReadbackClearsFailureWhenTheTargetBytesAreInstalled() {
        val installed = installedApk("def")
        val failed = target.copy(phase = UpdatePhase.FAILED, detail = "timeout")

        assertEquals(failed, recover(failed) { installed })

        requireNotNull(installed.baseApk).writeText("abc")
        val settled = recover(failed) { installed }

        assertEquals(UpdatePhase.COMPLETE, settled.phase)
        assertNull(settled.detail)
    }

    @Test
    fun aHigherInstalledVersionCompletesWithoutAnApkDigest() {
        val installed = UpdateRecovery.InstalledApk(57, null)

        val settled = recover(target.copy(targetMd5 = "")) { installed }

        assertEquals(UpdatePhase.COMPLETE, settled.phase)
        assertNull(settled.detail)
    }

    @Test
    fun idleAndCompleteRecordsSkipReadback() {
        for (current in listOf(UpdateState(), target.copy(phase = UpdatePhase.COMPLETE))) {
            val settled = recover(current) { throw AssertionError("unexpected APK readback") }

            assertEquals(current, settled)
        }
    }

    private fun installedApk(bytes: String): UpdateRecovery.InstalledApk {
        val file = temp.newFile("base.apk").apply { writeText(bytes) }
        return UpdateRecovery.InstalledApk(target.targetVersionCode, file)
    }

    private fun recover(
        current: UpdateState,
        publish: (String) -> Unit = {},
        installedApk: (PrimaryState) -> UpdateRecovery.InstalledApk?,
    ): UpdateState = runBlocking {
        val store = AppStateStore(temp.newFolder().resolve(AppStateStore.FILE_NAME))
        store.loadOrSeed(AppState(update = current))
        val published = AtomicReference(AppState())
        val record = PrimaryState(
            store = store,
            scope = this,
            readPublished = published::get,
            publish = { next, _ -> published.set(next) },
            reportError = { error(it) },
        )
        record.start {}
        assertNull(record.awaitLoad())

        val recovery = UpdateRecovery(record, this, { installedApk(record) }, publish) { error(it) }
        try {
            recovery.recover()?.join()
            val update = published.get().update
            assertEquals(update, store.loadOrSeed(AppState()).state.update)
            update
        } finally {
            coroutineContext.cancelChildren()
        }
    }
}
