package app.tekit.primary.update

import app.tekit.primary.PrimaryState
import app.tekit.state.AppState
import app.tekit.state.AppStateStore
import app.tekit.state.UpdatePhase
import app.tekit.state.UpdateState
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class UpdateRecoveryTest {
    @get:Rule val temp = TemporaryFolder()

    private val target = UpdateState(
        phase = UpdatePhase.INSTALLING,
        targetVersionCode = 110,
        targetMd5 = "900150983cd24fb0d6963f7d28e17f72",
        startedAt = 1_000L,
        targetProductVersion = "3.9.2",
    )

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

        val settled = recover(target) { record ->
            record.persist { it.copy(update = retry) }
            installed
        }

        assertEquals(retry, settled)
    }

    @Test
    fun differentBytesAtTheTargetVersionKeepAYoungInstallOpenEvenAfterTheDaemonReceipt() {
        val installed = installedApk("def")

        for (phase in listOf(UpdatePhase.INSTALLING, UpdatePhase.INSTALLED)) {
            val current = target.copy(phase = phase, startedAt = System.currentTimeMillis())
            assertEquals(current, recover(current) { installed })
        }
    }

    @Test
    fun theDeadlineReportsDifferentBytesAtTheTargetVersion() {
        val installed = installedApk("def")

        for (phase in listOf(UpdatePhase.INSTALLING, UpdatePhase.INSTALLED)) {
            val settled = recover(target.copy(phase = phase)) { installed }
            assertEquals(UpdatePhase.FAILED, settled.phase)
            assertEquals("更新超时：域内 Tekit 产品版本 3.9.2 的 APK 与更新包不一致", settled.detail)
        }
    }

    @Test
    fun theDeadlineReportsAnUnreadableBaseApkAtTheTargetVersion() {
        val installed = UpdateRecovery.InstalledApk(target.targetVersionCode.toLong(), temp.root.resolve("missing.apk"))

        val settled = recover(target) { installed }

        assertEquals(UpdatePhase.FAILED, settled.phase)
        assertEquals("更新超时：无法读取域内 Tekit 产品版本 3.9.2 的 APK", settled.detail)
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
    fun aDifferentRunningProductVersionCannotConfirmMatchingAndroidCodeAndBytes() {
        val installed = installedApk("abc")
        val current = target.copy(phase = UpdatePhase.INSTALLED, startedAt = System.currentTimeMillis())

        for (runningVersion in listOf("3.9.1", "3.9.3")) {
            assertEquals(current, recover(current, runningProductVersion = runningVersion) { installed })
            val settled = recover(target, runningProductVersion = runningVersion) { installed }
            assertEquals(UpdatePhase.FAILED, settled.phase)
            assertEquals(
                "更新超时：域内 Tekit 当前运行的产品版本 $runningVersion 与目标产品版本 3.9.2 不一致",
                settled.detail,
            )
        }
    }

    @Test
    fun aMissingOrMalformedTargetProductVersionCannotConfirmMatchingAndroidCodeAndBytes() {
        val installed = installedApk("abc")

        for (version in listOf("", "3.9.2-rc.1")) {
            val settled = recover(target.copy(targetProductVersion = version)) { installed }

            assertEquals(UpdatePhase.FAILED, settled.phase)
            assertEquals("更新超时：更新记录缺少有效的 Tekit 目标产品版本", settled.detail)
        }
    }

    @Test
    fun differentInstalledAndroidVersionCodesStayOpenUntilTheDeadline() {
        val file = installedApk("abc").baseApk
        val current = target.copy(startedAt = System.currentTimeMillis())

        for (code in listOf(109L, 111L)) {
            val installed = UpdateRecovery.InstalledApk(code, file)
            assertEquals(current, recover(current) { installed })
            val settled = recover(target) { installed }
            assertEquals(UpdatePhase.FAILED, settled.phase)
            assertEquals("更新超时：域内 Tekit 的已安装 Android 版本代码 $code 与目标 110 不一致", settled.detail)
        }
    }

    @Test
    fun theGraceCoversTheDaemonInstallTimeout() {
        assertTrue(UpdateRecovery.SETTLE_GRACE_MS > SelfUpdate.DEFAULT_TIMEOUT_MS)
    }

    @Test
    fun theDaemonReceiptCompletesWhenReadbackMatchesTheTarget() {
        val installed = installedApk("abc")

        val settled = recover(target.copy(phase = UpdatePhase.INSTALLED)) { installed }

        assertEquals(UpdatePhase.COMPLETE, settled.phase)
        assertNull(settled.detail)
    }

    @Test
    fun pendingRecordsWithoutAStartTimeSettleFromTheAvailableReadback() {
        val installed = installedApk("abc")
        val current = target.copy(startedAt = 0)
        assertEquals(UpdatePhase.COMPLETE, recover(current) { installed }.phase)

        val settled = recover(current) { null }
        assertEquals(UpdatePhase.FAILED, settled.phase)
        assertEquals("更新记录缺少有效的开始时间：无法读取域内 Tekit 的安装信息", settled.detail)
    }

    @Test
    fun repeatedReadbackDoesNotExtendTheDeadlineForAFutureTimestamp() = runTest {
        val current = target.copy(startedAt = Long.MAX_VALUE)
        val store = AppStateStore(temp.newFolder().resolve(AppStateStore.FILE_NAME))
        val record = loadRecord(store, current)
        val recovery = UpdateRecovery(
            record,
            backgroundScope,
            current.targetProductVersion,
            { null },
            io = StandardTestDispatcher(testScheduler),
        ) { error(it) }

        recovery.recover()?.join()
        val halfGrace = UpdateRecovery.SETTLE_GRACE_MS / 2
        advanceTimeBy(halfGrace)
        recovery.recover()?.join()
        assertEquals(current, record.state.update)
        advanceTimeBy(halfGrace)
        runCurrent()

        assertEquals(UpdatePhase.FAILED, record.state.update.phase)
        assertEquals(record.state.update, store.loadOrSeed(AppState()).update)
    }

    @Test
    fun recoveryReportsAWriteErrorAndSettlesAfterStorageRecovers() = runTest {
        val stateFile = temp.newFolder().resolve(AppStateStore.FILE_NAME)
        val store = AppStateStore(stateFile)
        val record = loadRecord(store, target)
        val blockedTempFile = File(stateFile.parentFile, "${stateFile.name}.tmp")
        assertTrue(blockedTempFile.mkdir())
        val installed = installedApk("abc")
        val errors = mutableListOf<String>()
        val recovery = UpdateRecovery(
            record,
            backgroundScope,
            target.targetProductVersion,
            { installed },
            io = StandardTestDispatcher(testScheduler),
        ) { errors += it }

        recovery.recover()?.join()
        assertTrue(errors.single().startsWith("保存 Tekit 更新状态失败"))
        assertEquals(target, record.state.update)
        assertEquals(target, store.loadOrSeed(AppState()).update)
        advanceTimeBy(UpdateRecovery.SETTLE_GRACE_MS)
        runCurrent()

        assertEquals(UpdatePhase.COMPLETE, record.state.update.phase)
        assertEquals(record.state.update, store.loadOrSeed(AppState()).update)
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
    fun idleAndCompleteRecordsSkipReadback() {
        for (current in listOf(UpdateState(), target.copy(phase = UpdatePhase.COMPLETE))) {
            val settled = recover(current) { throw AssertionError("unexpected APK readback") }

            assertEquals(current, settled)
        }
    }

    private fun installedApk(bytes: String): UpdateRecovery.InstalledApk {
        val file = temp.newFile("base.apk").apply { writeText(bytes) }
        return UpdateRecovery.InstalledApk(target.targetVersionCode.toLong(), file)
    }

    private fun recover(
        current: UpdateState,
        runningProductVersion: String = target.targetProductVersion,
        installedApk: (PrimaryState) -> UpdateRecovery.InstalledApk?,
    ): UpdateState = runBlocking {
        val store = AppStateStore(temp.newFolder().resolve(AppStateStore.FILE_NAME))
        val record = loadRecord(store, current)
        val recovery = UpdateRecovery(record, this, runningProductVersion, { installedApk(record) }) { error(it) }
        try {
            recovery.recover()?.join()
            val update = record.state.update
            assertEquals(update, store.loadOrSeed(AppState()).update)
            update
        } finally {
            coroutineContext.cancelChildren()
        }
    }

    private suspend fun CoroutineScope.loadRecord(store: AppStateStore, current: UpdateState): PrimaryState {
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
        return record
    }
}
