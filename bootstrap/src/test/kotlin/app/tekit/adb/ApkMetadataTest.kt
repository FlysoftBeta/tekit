package app.tekit.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ApkMetadataTest {
    private val apk = "the APK /data/local/tmp/tekit.apk"

    @Test
    fun acceptsTheFixedAndroidVersion() {
        requireTekitAndroidVersion(apk, 110L, "tekit")
    }

    @Test
    fun rejectsDifferentVersionCodesWithoutTruncatingTheReportedValue() {
        for (version in listOf(-1L, 0L, 109L, 111L, 0x1_0000_006eL)) {
            val failure = assertThrows(BootstrapFailure::class.java) {
                requireTekitAndroidVersion(apk, version, "tekit")
            }
            assertEquals("$apk has versionCode $version (expected 110)", failure.message)
        }
    }

    @Test
    fun rejectsAnyOtherAndroidVersionName() {
        for (name in listOf(null, "", " ", "3.0.0", "TEKIT", "tekit ")) {
            val failure = assertThrows(BootstrapFailure::class.java) {
                requireTekitAndroidVersion(apk, 110L, name)
            }
            assertEquals("$apk must have versionName tekit", failure.message)
        }
    }
}
