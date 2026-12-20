package app.tekit.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ApkMetadataTest {
    private val apkPath = "/data/local/tmp/tekit.apk"

    @Test
    fun acceptsThePositiveIntBoundaries() {
        assertEquals(1, requireApkVersionCode(apkPath, 1L))
        assertEquals(Int.MAX_VALUE, requireApkVersionCode(apkPath, Int.MAX_VALUE.toLong()))
    }

    @Test
    fun rejectsOutOfRangeVersionsAndReportsTheOriginalValue() {
        for (version in listOf(-1L, 0L, Int.MAX_VALUE.toLong() + 1, 0x1_0000_0001L, -0xffff_ffffL)) {
            val failure = assertThrows(BootstrapFailure::class.java) {
                requireApkVersionCode(apkPath, version)
            }
            assertEquals("the APK $apkPath has an invalid versionCode: $version", failure.message)
        }
    }
}
