package app.tekit.daemon.update

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmRow
import app.tekit.protocol.RpcException
import app.tekit.protocol.UpdatePhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateFlowTest {
    @Test
    fun installsMainFromTheRequestThenManagedFromTheMainInstalledApk() {
        val steps = FakeSteps()

        val status = flow(steps).run()

        assertEquals(UpdatePhase.INSTALLED, status.phase)
        assertEquals(TARGET_VERSION, status.targetVersionCode)
        assertEquals(1, steps.streamConsumes)
        assertEquals(
            listOf(
                "row:$TARGET_VERSION",
                "whitelist",
                "refresh",
                "install-main",
                "read-main",
                "row:$TARGET_VERSION",
                "install-managed:$MAIN_SOURCE",
                "read-managed",
                "restart:$MANAGED_SOURCE",
            ),
            steps.events,
        )
    }

    @Test
    fun rewritesTheMainRowToTheVersionMainReports() {
        val steps = FakeSteps().apply {
            mainInstalled = installed(versionCode = 57, versionName = "1.6.2")
            managedInstalled = installed(versionCode = 57, versionName = "1.6.2")
        }

        val status = flow(steps).run()

        assertEquals(TARGET_VERSION, status.targetVersionCode)
        assertEquals(listOf(TARGET_VERSION, 57), steps.rows.map { it.versionCode })
        assertEquals("1.6.2", steps.rows.last().versionName)
    }

    @Test
    fun mainInstallFailureRestoresTheMainRowAndLeavesTheManagedAppUntouched() {
        val steps = FakeSteps().apply {
            mainInstallFailure = RpcException(ErrorCode.INTERNAL, "main install failed")
        }

        val failure = assertThrows(RpcException::class.java) { flow(steps).run() }

        assertEquals("main install failed", failure.message)
        assertTrue(steps.events.contains("restore-main"))
        assertTrue(steps.events.none { it.startsWith("install-managed") })
        assertTrue(steps.events.none { it.startsWith("restart") })
        assertEquals(listOf(TARGET_VERSION), steps.rows.map { it.versionCode })
        assertTrue(steps.errors.isEmpty())
    }

    @Test
    fun mainInstallFailureWithNoAttachedMainKeepsTheTargetRow() {
        val steps = FakeSteps().apply {
            restoreResult = false
            mainInstallFailure = RpcException(ErrorCode.INTERNAL, "main install failed")
        }

        assertThrows(RpcException::class.java) {
            flow(steps, mainAttachedAtStart = false).run()
        }

        assertTrue(steps.errors.single().contains("no main Companion was attached"))
        assertTrue(steps.errors.single().contains("target row stays"))
        assertTrue(steps.events.none { it.startsWith("install-managed") })
        assertEquals(listOf(TARGET_VERSION), steps.rows.map { it.versionCode })
    }

    @Test
    fun mainInstallFailureAfterTheMainSessionChangedKeepsTheTargetRow() {
        val steps = FakeSteps().apply {
            restoreResult = false
            mainInstallFailure = RpcException(ErrorCode.INTERNAL, "main install failed")
        }

        assertThrows(RpcException::class.java) { flow(steps).run() }

        assertTrue(steps.errors.single().contains("session changed or ended"))
        assertEquals(listOf(TARGET_VERSION), steps.rows.map { it.versionCode })
    }

    @Test
    fun mainMissingIsRebuiltAndTheManagedAppIsStillInstalled() {
        val steps = FakeSteps().apply { restoreResult = false }

        val status = flow(steps, mainAttachedAtStart = false).run()

        assertEquals(UpdatePhase.INSTALLED, status.phase)
        assertTrue(steps.events.contains("install-main"))
        assertTrue(steps.events.contains("install-managed:$MAIN_SOURCE"))
        assertTrue(steps.events.contains("restart:$MANAGED_SOURCE"))
        assertTrue(steps.errors.isEmpty())
        assertEquals(listOf(TARGET_VERSION, TARGET_VERSION), steps.rows.map { it.versionCode })
    }

    @Test
    fun managedInstallFailureKeepsTheActualMainRowAndRecordsTheManagedState() {
        val steps = FakeSteps().apply {
            mainInstalled = installed(versionCode = 57, versionName = "1.6.2")
            managedInstalled = installed(versionCode = 55, versionName = "1.6.0")
            managedInstallFailure = RpcException(ErrorCode.INTERNAL, "managed install failed")
            managedAttached = true
        }

        val failure = assertThrows(RpcException::class.java) { flow(steps).run() }

        assertEquals("managed install failed", failure.message)
        assertEquals(listOf(TARGET_VERSION, 57), steps.rows.map { it.versionCode })
        assertTrue(steps.events.none { it.startsWith("restart") })
        val error = steps.errors.single()
        assertTrue(error.contains("installed as 57"))
        assertTrue(error.contains("managed App installed version 55"))
        assertTrue(error.contains("still attached"))
    }

    @Test
    fun managedInstallFailureRecordsThatTheManagedSessionIsGone() {
        val steps = FakeSteps().apply {
            managedInstalled = installed(versionCode = 55, versionName = "1.6.0")
            managedInstallFailure = RpcException(ErrorCode.INTERNAL, "managed install failed")
            managedAttached = false
        }

        assertThrows(RpcException::class.java) { flow(steps).run() }

        assertTrue(steps.errors.single().contains("gone or changed"))
        assertTrue(steps.errors.single().contains("managed App installed version 55"))
    }

    @Test
    fun mainRowWriteFailureDoesNotInstall() {
        val steps = FakeSteps().apply {
            rowWriteFailure = RpcException(ErrorCode.INTERNAL, "catalogue write failed")
        }

        assertThrows(RpcException::class.java) { flow(steps).run() }

        assertTrue(steps.rows.isEmpty())
        assertTrue(steps.events.none { it.startsWith("install") })
        assertTrue(steps.events.none { it == "restore-main" })
        assertTrue(steps.errors.isEmpty())
    }

    @Test
    fun managedInstallFailureThatStillReachedTheTargetSchedulesRestart() {
        val steps = FakeSteps().apply {
            managedInstallFailure = RpcException(ErrorCode.TIMEOUT, "managed reply timed out")
        }

        val failure = assertThrows(RpcException::class.java) { flow(steps).run() }

        assertEquals(ErrorCode.TIMEOUT, failure.code)
        assertTrue(steps.events.contains("restart:$MANAGED_SOURCE"))
        assertTrue(steps.errors.single().contains("restarting from its installed path"))
    }

    @Test
    fun managedReadbackBelowTheTargetFailsAndDoesNotRestart() {
        val steps = FakeSteps().apply {
            mainInstalled = installed(versionCode = 57, versionName = "1.6.2")
            managedInstalled = installed(versionCode = 55, versionName = "1.6.0")
        }

        val failure = assertThrows(RpcException::class.java) { flow(steps).run() }

        assertEquals(ErrorCode.INTERNAL, failure.code)
        assertTrue(steps.events.none { it.startsWith("restart") })
        assertEquals(listOf(TARGET_VERSION, 57), steps.rows.map { it.versionCode })
        assertTrue(steps.errors.single().contains("managed App installed version 55"))
    }

    @Test
    fun mainReadbackWithAnotherSignerStopsBeforeTheManagedInstall() {
        val steps = FakeSteps().apply {
            mainInstalled =
                installed(versionCode = 57, versionName = "1.6.2", signature = OTHER_SIGNATURE)
        }

        val failure = assertThrows(RpcException::class.java) { flow(steps).run() }

        assertEquals(ErrorCode.INTERNAL, failure.code)
        assertTrue(steps.events.none { it.startsWith("install-managed") })
        assertTrue(steps.events.none { it.startsWith("restart") })
        assertEquals(listOf(TARGET_VERSION), steps.rows.map { it.versionCode })
        assertTrue(steps.errors.single().contains("could not confirm or record"))
    }

    @Test
    fun whitelistFailureRestoresTheMainRowAndDoesNotInstall() {
        val steps = FakeSteps().apply {
            whitelistFailure = RpcException(ErrorCode.INTERNAL, "whitelist failed")
        }

        assertThrows(RpcException::class.java) { flow(steps).run() }

        assertTrue(steps.events.contains("restore-main"))
        assertTrue(steps.events.none { it.startsWith("install-main") })
        assertEquals(listOf(TARGET_VERSION), steps.rows.map { it.versionCode })
    }

    @Test
    fun preconditionsRefuseAnotherSignerAndALowerVersion() {
        assertEquals(
            ErrorCode.BAD_REQUEST,
            assertThrows(RpcException::class.java) {
                UpdateChecks.requireReplacement(request(), installed(signature = OTHER_SIGNATURE))
            }.code,
        )
        assertEquals(
            ErrorCode.BAD_REQUEST,
            assertThrows(RpcException::class.java) {
                UpdateChecks.requireReplacement(request(), installed(versionCode = TARGET_VERSION + 1))
            }.code,
        )
        UpdateChecks.requireReplacement(request(), installed())
    }

    @Test
    fun installedChecksRefuseAnotherSignerAndALowerVersion() {
        assertEquals(
            ErrorCode.INTERNAL,
            assertThrows(RpcException::class.java) {
                UpdateChecks.requireInstalled(
                    request(),
                    installed(signature = OTHER_SIGNATURE),
                    "the main Companion",
                )
            }.code,
        )
        assertEquals(
            ErrorCode.INTERNAL,
            assertThrows(RpcException::class.java) {
                UpdateChecks.requireInstalled(
                    request(),
                    installed(versionCode = TARGET_VERSION - 1),
                    "the main Companion",
                )
            }.code,
        )
        assertEquals(
            ErrorCode.INTERNAL,
            assertThrows(RpcException::class.java) {
                UpdateChecks.requireInstalled(
                    request(),
                    installed(sourceDir = ""),
                    "the main Companion",
                )
            }.code,
        )
        UpdateChecks.requireInstalled(request(), installed(), "the main Companion")
    }

    private fun flow(steps: FakeSteps, mainAttachedAtStart: Boolean = true): UpdateFlow {
        val request = request()
        return UpdateFlow(
            request = request,
            targetRow = UpdateRow.target(request, borrowed = null),
            mainAttachedAtStart = mainAttachedAtStart,
            steps = steps,
        )
    }

    private fun request(
        versionCode: Int = TARGET_VERSION,
        versionName: String = "1.6.1",
    ): UpdateRequest = UpdateRequest(
        versionCode = versionCode,
        versionName = versionName,
        signature = SIGNATURE,
        md5 = MD5,
        size = SIZE,
        timeoutMs = 120_000L,
    )

    private fun installed(
        versionCode: Int = TARGET_VERSION,
        versionName: String = "1.6.1",
        signature: String = SIGNATURE,
        sourceDir: String = MAIN_SOURCE,
    ): InstalledUpdateApp = InstalledUpdateApp(
        versionCode = versionCode,
        versionName = versionName,
        signature = signature,
        sourceDir = sourceDir,
    )

    private inner class FakeSteps : UpdateInstallSteps {
        val events = mutableListOf<String>()
        val rows = mutableListOf<MdmRow>()
        val errors = mutableListOf<String>()
        var streamConsumes = 0
        var mainInstallFailure: Exception? = null
        var rowWriteFailure: Exception? = null
        var whitelistFailure: Exception? = null
        var managedInstallFailure: Exception? = null
        var restoreResult = true
        var managedAttached = true
        var mainInstalled = installed()
        var managedInstalled = installed(sourceDir = MANAGED_SOURCE)

        override fun upsertMainRow(row: MdmRow) {
            rowWriteFailure?.let { throw it }
            rows += row
            events += "row:${row.versionCode}"
        }

        override fun addMainWhitelist() {
            events += "whitelist"
            whitelistFailure?.let { throw it }
        }

        override fun refreshMainMdm() {
            events += "refresh"
        }

        override fun installMainFromStream() {
            events += "install-main"
            streamConsumes++
            mainInstallFailure?.let { throw it }
        }

        override fun readMainInstalled(): InstalledUpdateApp {
            events += "read-main"
            return mainInstalled
        }

        override fun restoreMainRow(): Boolean {
            events += "restore-main"
            return restoreResult
        }

        override fun installManagedFromMain(mainSourceDir: String) {
            events += "install-managed:$mainSourceDir"
            managedInstallFailure?.let { throw it }
        }

        override fun readManagedInstalled(): InstalledUpdateApp {
            events += "read-managed"
            return managedInstalled
        }

        override fun managedSessionStillAttached(): Boolean {
            events += "managed-session"
            return managedAttached
        }

        override fun scheduleRestartFrom(sourceDir: String) {
            events += "restart:$sourceDir"
        }

        override fun recordError(message: String) {
            events += "record-error"
            errors += message
        }
    }

    private companion object {
        const val TARGET_VERSION = 56
        const val MD5 = "0123456789abcdef0123456789abcdef"
        const val SIGNATURE = "fedcba9876543210fedcba9876543210"
        const val OTHER_SIGNATURE = "00112233445566778899aabbccddeeff"
        const val SIZE = 12_345_678L
        const val MAIN_SOURCE = "/data/app/main/app.tekit/base.apk"
        const val MANAGED_SOURCE = "/data/app/managed/app.tekit/base.apk"
    }
}
