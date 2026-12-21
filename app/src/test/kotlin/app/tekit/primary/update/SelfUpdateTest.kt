package app.tekit.primary.update

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.UpdateInstallReceipt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SelfUpdateTest {
    @Test
    fun acceptsEqualAndNewerProductVersionsWithTheSameAndroidVersion() {
        val current = installed(productVersion = "3.9.1")
        SelfUpdatePolicy.validate(candidate(productVersion = "3.9.1"), current)
        SelfUpdatePolicy.validate(candidate(productVersion = "3.9.2"), current)
        SelfUpdatePolicy.validate(candidate(productVersion = "3.10.0"), current)
        SelfUpdatePolicy.validate(candidate(productVersion = "4.0.0"), current)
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
    fun rejectsALowerAndroidVersionCodeEvenWithANewerProductVersion() {
        val error =
            assertThrows(IllegalArgumentException::class.java) {
                SelfUpdatePolicy.validate(
                    candidate(versionCode = 109, productVersion = "4.0.0"),
                    installed(),
                )
            }

        assertTrue(error.message!!.contains("109"))
        assertTrue(error.message!!.contains("110"))
    }

    @Test
    fun rejectsChangesToFixedAndroidMetadata() {
        for (apk in listOf(candidate(versionCode = 111), candidate().copy(versionName = "3.0.0"))) {
            assertThrows(IllegalArgumentException::class.java) { SelfUpdatePolicy.validate(apk, installed()) }
        }
    }

    @Test
    fun rejectsAnOlderProductVersionWithTheSameAndroidVersion() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            SelfUpdatePolicy.validate(candidate(productVersion = "3.9.9"), installed(productVersion = "3.10.0"))
        }

        assertTrue(error.message!!.contains("3.9.9"))
        assertTrue(error.message!!.contains("3.10.0"))
    }

    @Test
    fun rejectsInvalidProductVersions() {
        for (version in listOf("", "tekit", "3.0", "3.0.0-rc.1", "3.00.0")) {
            assertThrows(IllegalArgumentException::class.java) {
                SelfUpdatePolicy.validate(candidate(productVersion = version), installed())
            }
        }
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

    @Test
    fun acceptsAReceiptForTheCandidateWithAnyDigestCase() {
        val apk = candidate()

        UpdateInstallReceipt(apk.versionCode, apk.md5).requireInstalledTarget(apk.versionCode, apk.md5)
        UpdateInstallReceipt(apk.versionCode, apk.md5.uppercase()).requireInstalledTarget(apk.versionCode, apk.md5)
    }

    @Test
    fun anotherApkAtAndroidVersionCode110LeavesInstallationUnconfirmed() {
        val apk = candidate()
        val otherReceipt = UpdateInstallReceipt(110, "900150983cd24fb0d6963f7d28e17f72")

        val failure = assertThrows(RpcException::class.java) {
            otherReceipt.requireInstalledTarget(apk.versionCode, apk.md5)
        }

        assertEquals(ErrorCode.PROTOCOL, failure.code)
        assertTrue(SelfUpdateCompletion.Failed(failure).unconfirmed)
    }

    @Test
    fun aDifferentAndroidVersionCodeLeavesInstallationUnconfirmed() {
        val apk = candidate()
        val otherReceipt = UpdateInstallReceipt(109, apk.md5)

        val failure = assertThrows(RpcException::class.java) {
            otherReceipt.requireInstalledTarget(apk.versionCode, apk.md5)
        }

        assertEquals(ErrorCode.PROTOCOL, failure.code)
        assertTrue(SelfUpdateCompletion.Failed(failure).unconfirmed)
    }

    private fun candidate(
        packageName: String = "app.tekit",
        versionCode: Int = 110,
        productVersion: String = "3.0.0",
        signature: String = "aabbccdd",
    ): SelfApk =
        SelfApk(
            packageName = packageName,
            versionCode = versionCode,
            versionName = "tekit",
            productVersion = productVersion,
            signature = signature,
            md5 = "0123456789abcdef0123456789abcdef",
            size = 12_345_678L,
        )

    private fun installed(
        productVersion: String = "3.0.0",
        signature: String = "aabbccdd",
    ): InstalledSelf = InstalledSelf(versionCode = 110, productVersion = productVersion, signature = signature)
}
