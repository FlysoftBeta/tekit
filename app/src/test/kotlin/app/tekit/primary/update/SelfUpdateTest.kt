package app.tekit.primary.update

import app.tekit.protocol.ErrorCode
import app.tekit.protocol.RpcException
import app.tekit.protocol.UpdatePhase
import app.tekit.protocol.UpdateStatus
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
    fun onlyAnInstalledReplyForTheRequestedAndroidVersionCodeConfirmsTheReceipt() {
        UpdateStatus(UpdatePhase.INSTALLED, 110).requireInstalledTarget(110)

        val wrongReplies = listOf(UpdateStatus(UpdatePhase.FAILED, 110), UpdateStatus(UpdatePhase.INSTALLED, 109))
        for (reply in wrongReplies) {
            val failure = assertThrows(RpcException::class.java) { reply.requireInstalledTarget(110) }

            assertEquals(ErrorCode.PROTOCOL, failure.code)
            assertTrue(failure.code.updateInstallUnconfirmed)
            assertTrue(failure.message.orEmpty().contains("${reply.phase}、Android 版本代码 ${reply.targetVersionCode}"))
        }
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
