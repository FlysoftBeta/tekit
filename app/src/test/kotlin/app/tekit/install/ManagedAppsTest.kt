package app.tekit.install

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmInstalled
import app.tekit.protocol.MdmRow
import app.tekit.protocol.RpcException
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ManagedAppsTest {
    @Test
    fun toMdmRowMapsTheLocalApk() {
        val local =
            LocalApk(
                packageName = "com.example.app",
                versionCode = 42,
                versionName = "1.2.3",
                signature = "00112233",
                md5 = "aabbccdd",
                size = 1234L,
                label = "示例应用",
                file = File("/data/local/tmp/example.apk"),
            )

        assertEquals(
            MdmRow(
                appId = 0L,
                name = "示例应用",
                iconUrl = null,
                packageName = "com.example.app",
                downloadUrl = "",
                type = 0,
                size = 1234L,
                versionCode = 42,
                versionName = "1.2.3",
                signature = "00112233",
                md5 = "aabbccdd",
                rating = 0f,
            ),
            ManagedApps.toMdmRow(local),
        )
    }

    @Test
    fun aDefiniteFailureDropsTheClaim() {
        assertFalse(InstallClaimPolicy.survives(ErrorCode.BAD_REQUEST))
        assertFalse(InstallClaimPolicy.survives(ErrorCode.UNAVAILABLE))
        assertFalse(InstallClaimPolicy.survives(ErrorCode.PERMISSION_DENIED))
        assertFalse(InstallClaimPolicy.survives(ErrorCode.NOT_FOUND))
        assertFalse(InstallClaimPolicy.survives(ErrorCode.PROTOCOL))
    }

    @Test
    fun aPossibleExecutionKeepsTheClaim() {
        assertTrue(InstallClaimPolicy.survives(ErrorCode.TIMEOUT))
        assertTrue(InstallClaimPolicy.survives(ErrorCode.DISCONNECTED))
        assertTrue(InstallClaimPolicy.survives(ErrorCode.IO_ERROR))
        assertTrue(InstallClaimPolicy.survives(ErrorCode.INTERNAL))
    }

    @Test
    fun aFailedRowWriteDropsTheClaimAndAFailedInstallDependsOnTheCode() {
        assertFalse(installClaimSurvives(InstallStep.WRITE_ROW, ErrorCode.TIMEOUT))
        assertFalse(installClaimSurvives(InstallStep.INSTALL, ErrorCode.BAD_REQUEST))
        assertTrue(installClaimSurvives(InstallStep.INSTALL, ErrorCode.TIMEOUT))
        assertTrue(installClaimSurvives(InstallStep.INSTALL, ErrorCode.PROTOCOL))
        assertTrue(installClaimSurvives(InstallStep.CORRECT_ROW, ErrorCode.BAD_REQUEST))
    }

    @Test
    fun aFailedAppStateWriteReportsThatTheApkIsInstalled() {
        val diskFull = IOException("disk full")
        val failure = assertThrows(InstallPackageException::class.java) {
            saveInstalledResult("Example") { throw diskFull }
        }

        assertTrue(failure.message.orEmpty().contains("APK 已安装"))
        assertTrue(failure.message.orEmpty().contains("安装记录待核对"))
        assertSame(diskFull, failure.cause)
    }

    @Test
    fun cancellationDoesNotBecomeAnInstallFailure() {
        val cancelled = CancellationException("cancelled")
        assertSame(
            cancelled,
            assertThrows(CancellationException::class.java) {
                saveInstalledResult("Example") { throw cancelled }
            },
        )
    }

    @Test
    fun theCatalogueRowIsWrittenInstalledAndCorrected() = runBlocking {
        val events = mutableListOf<String>()

        val result = installCatalogueRow(
            row = row(versionCode = 7),
            writeRow = { written -> events += "write:${written.versionCode}" },
            install = {
                events += "install"
                MdmInstalled(packageName = "com.example.app", versionCode = 9, versionName = "1.9")
            },
            onStep = { step -> events += "step:$step" },
        )

        assertEquals(
            listOf(
                "step:WRITE_ROW",
                "write:7",
                "step:INSTALL",
                "install",
                "step:CORRECT_ROW",
                "write:9",
            ),
            events,
        )
        assertEquals(9, result.versionCode)
        assertEquals("1.9", result.versionName)
    }

    @Test
    fun theRowIsNotWrittenAgainWhenTheInstalledVersionMatches() = runBlocking {
        val events = mutableListOf<String>()
        val requested = row(versionCode = 7)

        val result = installCatalogueRow(
            row = requested,
            writeRow = { written -> events += "write:${written.versionCode}" },
            install = {
                events += "install"
                MdmInstalled(packageName = "com.example.app", versionCode = 7, versionName = "1.7")
            },
        )

        assertEquals(listOf("write:7", "install"), events)
        assertEquals(requested, result)
    }

    @Test
    fun aFailedInstallStopsBeforeTheCorrectionWrite() = runBlocking {
        val events = mutableListOf<String>()
        val requested = row(versionCode = 7)

        val failure = runCatching {
            installCatalogueRow(
                row = requested,
                writeRow = { written -> events += "write:${written.versionCode}" },
                install = {
                    events += "install"
                    throw RpcException(ErrorCode.TIMEOUT, "no reply")
                },
            )
        }.exceptionOrNull()

        assertTrue(failure is RpcException)
        assertEquals(listOf("write:7", "install"), events)
    }

    @Test
    fun aFailedRowWriteStopsBeforeTheInstall() = runBlocking {
        val events = mutableListOf<String>()
        val requested = row(versionCode = 7)

        val failure = runCatching {
            installCatalogueRow(
                row = requested,
                writeRow = {
                    events += "write:${it.versionCode}"
                    throw RpcException(ErrorCode.UNAVAILABLE, "no daemon")
                },
                install = {
                    events += "install"
                    MdmInstalled("com.example.app", 7, "1.7")
                },
            )
        }.exceptionOrNull()

        assertTrue(failure is RpcException)
        assertEquals(listOf("write:7"), events)
    }

    @Test
    fun theRowIsCorrectedOnlyWhenTheInstalledVersionDiffers() {
        val requested = row(versionCode = 7)

        assertNull(correctedRow(requested, MdmInstalled("com.example.app", 7, "1.7")))
        assertEquals(
            row(versionCode = 9),
            correctedRow(requested, MdmInstalled("com.example.app", 9, "1.9")),
        )
    }

    @Test
    fun theInstallDeadlineOutlivesTheDaemonTimeout() {
        assertEquals(330_000L, installRpcTimeout(300_000L))
        assertEquals(Long.MAX_VALUE, installRpcTimeout(Long.MAX_VALUE))
    }

    private fun row(versionCode: Int): MdmRow = MdmRow(
        appId = 0L,
        name = "Example",
        iconUrl = null,
        packageName = "com.example.app",
        downloadUrl = "",
        type = 0,
        size = 1_024L,
        versionCode = versionCode,
        versionName = "1.$versionCode",
        signature = "fedcba9876543210fedcba9876543210",
        md5 = "0123456789abcdef0123456789abcdef",
        rating = 0f,
    )
}
