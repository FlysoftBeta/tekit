package app.tekit.daemon.update

import app.tekit.daemon.install.FrameworkInstall
import app.tekit.daemon.system.ExpectedFile
import app.tekit.daemon.system.InstallMetadata
import app.tekit.protocol.Endpoints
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
    fun mainInstalledInstallsMainFromTheRequestThenManagedFromTheMainInstalledApk() {
        val steps = FakeSteps()

        val status = flow(steps).run()

        assertEquals(UpdatePhase.INSTALLED, status.phase)
        assertEquals(TARGET_VERSION, status.targetVersionCode)
        assertEquals(1, steps.requestStreamConsumes)
        assertEquals(
            listOf(
                "row:$TARGET_VERSION",
                "whitelist:${Endpoints.APP_PACKAGE}",
                "install-main",
                "read-main",
                "row:$TARGET_VERSION",
                "refresh",
                "whitelist:${Endpoints.APP_PACKAGE}",
                "install-managed:$MAIN_SOURCE",
                "read-managed",
                "restart:$MANAGED_SOURCE",
            ),
            steps.events,
        )
    }

    @Test
    fun mainPresentRewritesTheMainRowToTheVersionMainReports() {
        val steps = FakeSteps().apply {
            mainReadback = installed(versionCode = 57, versionName = "1.6.2")
            managedReadback = installed(versionCode = 57, versionName = "1.6.2")
        }

        val status = flow(steps).run()

        assertEquals(TARGET_VERSION, status.targetVersionCode)
        assertEquals(listOf(TARGET_VERSION, 57), steps.rows.map { it.versionCode })
        assertEquals("1.6.2", steps.rows.last().versionName)
    }

    @Test
    fun mainAbsentInstallsTheManagedAppThroughThePrimitiveAndWritesNoMainRegistration() {
        val steps = FakeSteps().apply { mainAtStart = null }

        val status = flow(steps).run()

        assertEquals(UpdatePhase.INSTALLED, status.phase)
        assertEquals(TARGET_VERSION, status.targetVersionCode)
        assertEquals(1, steps.requestStreamConsumes)
        assertEquals(
            listOf(
                "whitelist:${Endpoints.APP_PACKAGE}",
                "install-managed-stream",
                "refresh",
                "read-managed",
                "restart:$MANAGED_SOURCE",
            ),
            steps.events,
        )
        assertTrue(steps.rows.isEmpty())
        assertTrue(steps.errors.isEmpty())
        assertTrue(steps.events.none { it == "install-main" })
        assertTrue(steps.events.none { it == "restore-main" })
        assertTrue(steps.events.none { it == "read-main" })
        assertTrue("whitelist:${Endpoints.APP_PACKAGE}" in steps.events)
        assertTrue("refresh" in steps.events)
    }

    @Test
    fun mainAbsentManagedFailureRecordsTheManagedStateWithoutMainRecovery() {
        val steps = FakeSteps().apply {
            mainAtStart = null
            managedReadback = installed(versionCode = 55, versionName = "1.6.0")
            managedInstallFailure = RpcException(ErrorCode.INTERNAL, "managed install failed")
            managedAttached = true
        }

        val failure = assertThrows(RpcException::class.java) { flow(steps).run() }

        assertEquals("managed install failed", failure.message)
        assertEquals(
            listOf(
                "whitelist:${Endpoints.APP_PACKAGE}",
                "install-managed-stream",
                "managed-session",
                "read-managed",
                "record-error",
            ),
            steps.events,
        )
        assertTrue(steps.rows.isEmpty())
        val error = steps.errors.single()
        assertTrue(error.contains("no main Companion installed"))
        assertTrue(error.contains("managed App installed version 55"))
        assertTrue(error.contains("still attached"))
        assertTrue(
            steps.events.none {
                it == "install-main" || it == "restore-main" || it == "read-main"
            },
        )
    }

    @Test
    fun targetBelowTheInstalledMainIsRefusedBeforeAnyWrite() {
        val steps = FakeSteps().apply {
            mainAtStart = installed(versionCode = TARGET_VERSION + 1, versionName = "1.6.2")
        }

        val failure = assertThrows(RpcException::class.java) { flow(steps).run() }

        assertEquals(ErrorCode.BAD_REQUEST, failure.code)
        assertTrue(steps.events.isEmpty())
        assertTrue(steps.rows.isEmpty())
        assertTrue(steps.errors.isEmpty())
    }

    @Test
    fun targetBelowTheInstalledManagedAppIsRefusedWhenTheMainIsAbsent() {
        val steps = FakeSteps().apply {
            mainAtStart = null
            managedAtStart = installed(
                versionCode = TARGET_VERSION + 1,
                versionName = "1.6.2",
                sourceDir = MANAGED_SOURCE,
            )
        }

        val failure = assertThrows(RpcException::class.java) { flow(steps).run() }

        assertEquals(ErrorCode.BAD_REQUEST, failure.code)
        assertTrue(steps.events.isEmpty())
        assertTrue(steps.rows.isEmpty())
        assertTrue(steps.errors.isEmpty())
    }

    @Test
    fun targetSignedByAnotherKeyThanTheInstalledMainIsRefusedBeforeAnyWrite() {
        val steps = FakeSteps().apply {
            mainAtStart = installed(signature = OTHER_SIGNATURE)
        }

        val failure = assertThrows(RpcException::class.java) { flow(steps).run() }

        assertEquals(ErrorCode.BAD_REQUEST, failure.code)
        assertTrue(steps.events.isEmpty())
        assertTrue(steps.rows.isEmpty())
        assertTrue(steps.errors.isEmpty())
    }

    @Test
    fun mainInstallFailureRestoresTheMainRowAndLeavesTheManagedAppUntouched() {
        val steps = FakeSteps().apply {
            mainInstallFailure = RpcException(ErrorCode.INTERNAL, "main install failed")
        }

        val failure = assertThrows(RpcException::class.java) { flow(steps).run() }

        assertEquals("main install failed", failure.message)
        assertTrue(steps.events.contains("restore-main"))
        assertTrue(steps.events.none { it == "install-managed:$MAIN_SOURCE" })
        assertTrue(steps.events.none { it.startsWith("restart") })
        assertEquals(listOf(TARGET_VERSION), steps.rows.map { it.versionCode })
        assertTrue(steps.errors.isEmpty())
    }

    @Test
    fun mainInstallFailureWithNoAttachedMainSessionKeepsTheTargetRow() {
        val steps = FakeSteps().apply {
            restoreResult = false
            mainSessionAttachedAtStart = false
            mainInstallFailure = RpcException(ErrorCode.INTERNAL, "main install failed")
        }

        assertThrows(RpcException::class.java) { flow(steps).run() }

        assertTrue(steps.errors.single().contains("no main Companion was attached"))
        assertTrue(steps.errors.single().contains("target row stays"))
        assertTrue(steps.events.none { it == "install-managed:$MAIN_SOURCE" })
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
    fun managedInstallFailureKeepsTheActualMainRowAndRecordsTheManagedState() {
        val steps = FakeSteps().apply {
            mainReadback = installed(versionCode = 57, versionName = "1.6.2")
            managedReadback = installed(versionCode = 55, versionName = "1.6.0")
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
            managedReadback = installed(versionCode = 55, versionName = "1.6.0")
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
            mainReadback = installed(versionCode = 57, versionName = "1.6.2")
            managedReadback = installed(versionCode = 55, versionName = "1.6.0")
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
            mainReadback =
                installed(versionCode = 57, versionName = "1.6.2", signature = OTHER_SIGNATURE)
        }

        val failure = assertThrows(RpcException::class.java) { flow(steps).run() }

        assertEquals(ErrorCode.INTERNAL, failure.code)
        assertTrue(steps.events.none { it == "install-managed:$MAIN_SOURCE" })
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
        assertTrue(steps.events.none { it == "install-main" })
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

    private fun flow(steps: FakeSteps): UpdateFlow {
        val request = request()
        val main = steps.mainAtStart
        return UpdateFlow(
            request = request,
            targetRow = main?.let { UpdateRow.target(request, borrowed = null) },
            managedInstalledAtStart = steps.managedAtStart,
            mainInstalledAtStart = main,
            mainSessionAttachedAtStart = steps.mainSessionAttachedAtStart,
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
        var requestStreamConsumes = 0
        var mainInstallFailure: Exception? = null
        var rowWriteFailure: Exception? = null
        var whitelistFailure: Exception? = null
        var managedInstallFailure: Exception? = null
        var restoreResult = true
        var managedAttached = true
        var mainAtStart: InstalledUpdateApp? = installed()
        var managedAtStart: InstalledUpdateApp = installed(sourceDir = MANAGED_SOURCE)
        var mainReadback: InstalledUpdateApp = installed()
        var managedReadback: InstalledUpdateApp = installed(sourceDir = MANAGED_SOURCE)
        var mainSessionAttachedAtStart = true

        private val framework = FrameworkInstall(
            addToWhitelist = { packageName ->
                events += "whitelist:$packageName"
                whitelistFailure?.let { throw it }
            },
        )

        private fun install(event: String, consumesStream: Boolean, failure: Exception?) {
            framework.install(
                metadata = InstallMetadata(Endpoints.APP_PACKAGE, TARGET_VERSION),
                expected = listOf(ExpectedFile(SIZE, MD5)),
                fileCount = 1,
                timeoutMs = TIMEOUT_MS,
            ) {
                events += event
                if (consumesStream) requestStreamConsumes++
                failure?.let { throw it }
            }
        }

        override fun upsertMainRow(row: MdmRow) {
            rowWriteFailure?.let { throw it }
            rows += row
            events += "row:${row.versionCode}"
        }

        override fun refreshMainMdm() {
            events += "refresh"
        }

        override fun installMainFromStream() {
            install("install-main", consumesStream = true, failure = mainInstallFailure)
        }

        override fun readMainInstalled(): InstalledUpdateApp {
            events += "read-main"
            return mainReadback
        }

        override fun restoreMainRow(): Boolean {
            events += "restore-main"
            return restoreResult
        }

        override fun installManagedFromMain(mainSourceDir: String) {
            install(
                "install-managed:$mainSourceDir",
                consumesStream = false,
                failure = managedInstallFailure,
            )
        }

        override fun installManagedFromStream() {
            install("install-managed-stream", consumesStream = true, failure = managedInstallFailure)
        }

        override fun readManagedInstalled(): InstalledUpdateApp {
            events += "read-managed"
            return managedReadback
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
        const val TIMEOUT_MS = 120_000L
        const val MAIN_SOURCE = "/data/app/main/app.tekit/base.apk"
        const val MANAGED_SOURCE = "/data/app/managed/app.tekit/base.apk"
    }
}
