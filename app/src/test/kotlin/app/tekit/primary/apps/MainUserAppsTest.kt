package app.tekit.primary.apps

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmRow
import app.tekit.protocol.RpcException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MainUserAppsTest {
    @Test
    fun toMdmRowMapsTheLocalApk() {
        val local =
            LocalApk(
                packageName = "com.example.app",
                longVersionCode = 42L,
                manifestVersionName = "1.2.3",
                signature = "00112233",
                md5 = "aabbccdd",
                size = 1234L,
                label = "示例应用",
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
            local.toMdmRow(),
        )
    }

    @Test
    fun aDefiniteFailureDropsTheClaim() {
        assertFalse(InstallClaimPolicy.survives(ErrorCode.BAD_REQUEST))
        assertFalse(InstallClaimPolicy.survives(ErrorCode.UNAVAILABLE))
        assertFalse(InstallClaimPolicy.survives(ErrorCode.PERMISSION_DENIED))
        assertFalse(InstallClaimPolicy.survives(ErrorCode.NOT_FOUND))
        assertFalse(InstallClaimPolicy.survives(ErrorCode.PROTOCOL))
        assertFalse(isSystemAppInstallUnconfirmed(RpcException(ErrorCode.PROTOCOL, "invalid APK")))
    }

    @Test
    fun ambiguousRpcFailuresRequireConfirmation() {
        for (code in listOf(ErrorCode.TIMEOUT, ErrorCode.DISCONNECTED, ErrorCode.IO_ERROR, ErrorCode.INTERNAL)) {
            assertTrue(InstallClaimPolicy.survives(code))
            assertTrue(isSystemAppInstallUnconfirmed(RpcException(code, "no confirmed install")))
            assertTrue(isPackageUninstallUnconfirmed(RpcException(code, "no confirmed uninstall")))
        }
    }

    @Test
    fun uninstallFailureDistinguishesTheRpcOutcomeFromRecordWriteFailure() {
        val unavailable = RpcException(ErrorCode.UNAVAILABLE, "no ready session")
        assertFalse(isPackageUninstallUnconfirmed(unavailable))
        assertEquals(OutsideUninstallFailure.Failed("no ready session"), outsideUninstallFailure(unavailable))
        assertEquals(
            OutsideUninstallFailure.Unconfirmed("no confirmed uninstall"),
            outsideUninstallFailure(RpcException(ErrorCode.TIMEOUT, "no confirmed uninstall")),
        )
        assertEquals(
            OutsideUninstallFailure.RecordWriteFailed("uninstalled but could not save the local record"),
            outsideUninstallFailure(InstallPackageException("uninstalled but could not save the local record")),
        )
    }

    @Test
    fun theInstallDeadlineOutlivesTheDaemonTimeout() {
        assertEquals(330_000L, installRpcTimeout(300_000L))
        assertEquals(Long.MAX_VALUE, installRpcTimeout(Long.MAX_VALUE))
    }
}
