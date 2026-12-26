package app.tekit.update

import java.io.File
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Locks the candidate checks of a self update; the Android inspection is not exercised here. */
class SelfUpdateTest {
    @Test
    fun acceptsTheInstalledVersionAndANewerOne() {
        SelfUpdatePolicy.validate(candidate(versionCode = 55), installed(versionCode = 55))
        SelfUpdatePolicy.validate(candidate(versionCode = 56), installed(versionCode = 55))
    }

    @Test
    fun rejectsAnotherPackage() {
        val error =
            assertThrows(IllegalArgumentException::class.java) {
                SelfUpdatePolicy.validate(
                    candidate(packageName = "com.example.other"),
                    installed(),
                )
            }

        assertTrue(error.message!!.contains("app.tekit"))
        assertTrue(error.message!!.contains("com.example.other"))
    }

    @Test
    fun rejectsAnOlderVersion() {
        val error =
            assertThrows(IllegalArgumentException::class.java) {
                SelfUpdatePolicy.validate(
                    candidate(versionCode = 54),
                    installed(versionCode = 55),
                )
            }

        assertTrue(error.message!!.contains("54"))
        assertTrue(error.message!!.contains("55"))
    }

    @Test
    fun rejectsAnotherSignature() {
        val error =
            assertThrows(IllegalArgumentException::class.java) {
                SelfUpdatePolicy.validate(
                    candidate(signature = "00112233"),
                    installed(signature = "aabbccdd"),
                )
            }

        assertTrue(error.message!!.contains("signature"))
    }

    private fun candidate(
        packageName: String = "app.tekit",
        versionCode: Int = 55,
        signature: String = "aabbccdd",
    ): SelfApk =
        SelfApk(
            packageName = packageName,
            versionCode = versionCode,
            versionName = "2.0.0",
            signature = signature,
            md5 = "0123456789abcdef0123456789abcdef",
            size = 12_345_678L,
            file = File("tekit.apk"),
        )

    private fun installed(
        versionCode: Int = 55,
        signature: String = "aabbccdd",
    ): InstalledSelf = InstalledSelf(versionCode = versionCode, signature = signature)
}
