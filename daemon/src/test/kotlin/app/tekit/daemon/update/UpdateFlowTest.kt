package app.tekit.daemon.update

import app.tekit.protocol.Endpoints
import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.UpdateInstallParams
import app.tekit.protocol.UpdateInstallReceipt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UpdateFlowTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun sameVersionReplacementReturnsVerifiedApkIdentityAndRestartsFromItsPath() {
        val newApk = folder.newFile("updated.apk")
        val steps = FakeSteps().apply {
            install = {
                newApk.writeText(TARGET_BYTES)
                installed = installed.copy(sourceDir = newApk.path)
            }
        }

        assertEquals(UpdateInstallReceipt(versionCode = 110, md5 = TARGET_MD5), flow(steps).run())

        assertEquals(1, steps.installCount)
        assertEquals(listOf(newApk.path), steps.restarts)
        assertTrue(steps.errors.isEmpty())
    }

    @Test
    fun rejectsAnUpdateWhenPrimaryIsMissing() {
        val missing = RpcException(ErrorCode.NOT_FOUND, "Primary is not installed")
        val steps = FakeSteps().apply { readInstalled = { throw missing } }

        assertSame(missing, failureOf(steps))
        assertEquals(0, steps.installCount)
        assertTrue(steps.restarts.isEmpty())
    }

    @Test
    fun rejectsAnotherSignerBeforeInstalling() {
        val steps = FakeSteps().apply { installed = installed.copy(signature = OTHER_SIGNATURE) }

        assertEquals(ErrorCode.BAD_REQUEST, failureOf(steps).code)
        assertEquals(0, steps.installCount)
        assertTrue(steps.restarts.isEmpty())
    }

    @Test
    fun rejectsDowngradingTheInstalledPrimary() {
        val steps = FakeSteps().apply { installed = installed.copy(versionCode = 111) }

        assertEquals(ErrorCode.BAD_REQUEST, failureOf(steps).code)
        assertEquals(0, steps.installCount)
        assertTrue(steps.restarts.isEmpty())
    }

    @Test
    fun successfulInstallWithPreviousBytesCannotReturnAReceipt() {
        val steps = FakeSteps().apply { install = {} }

        assertEquals(ErrorCode.INTERNAL, failureOf(steps).code)
        assertTrue(steps.errors.single().contains("digest does not match"))
        assertTrue(steps.restarts.isEmpty())
    }

    @Test
    fun failedSameVersionInstallWithPreviousBytesDoesNotRestart() {
        val timeout = RpcException(ErrorCode.TIMEOUT, "the install result timed out")
        val steps = FakeSteps().apply { install = { throw timeout } }

        assertSame(timeout, failureOf(steps))
        assertTrue(steps.errors.single().contains("digest does not match"))
        assertTrue(steps.restarts.isEmpty())
    }

    @Test
    fun failedInstallWithTheRequestedBytesRestartsButPreservesTheError() {
        val timeout = RpcException(ErrorCode.TIMEOUT, "the install result timed out")
        val steps = FakeSteps().apply {
            install = {
                apk.writeText(TARGET_BYTES)
                throw timeout
            }
        }

        assertSame(timeout, failureOf(steps))
        assertEquals(listOf(steps.apk.path), steps.restarts)
        assertTrue(steps.errors.single().contains(timeout.message.orEmpty()))
    }

    @Test
    fun missingInstalledApkCannotConfirmTheUpdate() {
        val steps = FakeSteps().apply {
            install = { installed = installed.copy(sourceDir = apk.resolveSibling("missing.apk").path) }
        }

        assertEquals(ErrorCode.IO_ERROR, failureOf(steps).code)
        assertTrue(steps.restarts.isEmpty())
    }

    @Test
    fun differentInstalledSizeCannotConfirmTheUpdate() {
        val steps = FakeSteps().apply { install = { apk.writeText(TARGET_BYTES + "x") } }

        assertEquals(ErrorCode.INTERNAL, failureOf(steps).code)
        assertTrue(steps.errors.single().contains("size does not match"))
        assertTrue(steps.restarts.isEmpty())
    }

    @Test
    fun matchingBytesCannotConfirmADifferentSignerOrAndroidVersion() {
        val steps = FakeSteps()
        val actual = steps.installed
        for (wrong in listOf(
            actual.copy(signature = OTHER_SIGNATURE),
            actual.copy(versionCode = 109),
            actual.copy(versionCode = 111),
            actual.copy(versionName = "different"),
        )) {
            steps.installed = actual
            steps.install = {
                steps.apk.writeText(TARGET_BYTES)
                steps.installed = wrong
            }

            assertEquals(ErrorCode.INTERNAL, failureOf(steps).code)
            assertTrue(steps.restarts.isEmpty())
        }
    }

    private fun failureOf(steps: FakeSteps): RpcException =
        assertThrows(RpcException::class.java) { flow(steps).run() }

    private fun flow(steps: FakeSteps): UpdateFlow {
        val request = UpdateRequest.validate(
            UpdateInstallParams(
                packageName = Endpoints.APP_PACKAGE,
                versionCode = 110,
                versionName = "tekit",
                signature = SIGNATURE,
                md5 = TARGET_MD5,
                size = TARGET_BYTES.length.toLong(),
                timeoutMs = 120_000L,
            ),
            fileCount = 1,
        )
        return UpdateFlow(request, steps)
    }

    private inner class FakeSteps : UpdateInstallSteps {
        val apk = folder.newFile("base.apk").apply { writeText("former-apk") }
        val restarts = mutableListOf<String>()
        val errors = mutableListOf<String>()
        var installed = InstalledUpdateApp(
            versionCode = 110,
            versionName = "tekit",
            signature = SIGNATURE,
            sourceDir = apk.path,
        )
        var installCount = 0
        var install: () -> Unit = { apk.writeText(TARGET_BYTES) }
        var readInstalled: () -> InstalledUpdateApp = { installed }

        override fun installManagedFromStream() {
            installCount++
            install()
        }

        override fun readManagedInstalled(): InstalledUpdateApp = readInstalled()

        override fun managedSessionStillAttached(): Boolean = true

        override fun scheduleRestartFrom(sourceDir: String) {
            restarts += sourceDir
        }

        override fun recordError(message: String) {
            errors += message
        }
    }

    private companion object {
        const val TARGET_BYTES = "target-apk"
        const val TARGET_MD5 = "a837c69947a6a27ff563d5355f2e7dc3"
        const val SIGNATURE = "fedcba9876543210fedcba9876543210"
        const val OTHER_SIGNATURE = "00112233445566778899aabbccddeeff"
    }
}
