package app.tekit

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.MdmRow
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun theInstallDeadlineOutlivesTheDaemonTimeout() {
        assertEquals(330_000L, installRpcTimeout(300_000L))
        assertEquals(Long.MAX_VALUE, installRpcTimeout(Long.MAX_VALUE))
    }
}
