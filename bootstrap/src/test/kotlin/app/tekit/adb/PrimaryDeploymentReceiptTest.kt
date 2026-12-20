package app.tekit.adb

import java.io.File
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PrimaryDeploymentReceiptTest {
    @get:Rule
    val files = TemporaryFolder()

    @Test
    fun deploymentUsesTheApkThatSuppliesTheProductVersion() {
        val base = files.newFile("base.apk")
        val alias = File(files.root, "./base.apk")
        assertEquals(base.absolutePath, BootstrapMain.resolveApkPath(null, base.path))
        assertEquals(base.absolutePath, BootstrapMain.resolveApkPath(alias.path, base.path))

        val other = files.newFile("other.apk")
        assertThrows(BootstrapFailure::class.java) { BootstrapMain.resolveApkPath(other.path, base.path) }
        for (path in listOf(null, "", base.path + File.pathSeparator + other.path)) {
            assertThrows(BootstrapFailure::class.java) { BootstrapMain.resolveApkPath(base.path, path) }
        }
    }

    @Test
    fun reportsTheInstalledDigestAndBothVersions() {
        val base = files.newFile("base.apk").apply { writeText("abc") }
        val name = "v3.0+build_1-beta"
        assertEquals("$RECEIPT versionName=$name$PRODUCT_VERSION_FIELD", receipt(base, name))

        val longestName = "a".repeat(128)
        assertEquals("$RECEIPT versionName=$longestName$PRODUCT_VERSION_FIELD", receipt(base, longestName))
    }

    @Test
    fun omitsMissingOrUnsafeVersionNames() {
        val base = files.newFile("base.apk").apply { writeText("abc") }
        for (name in listOf(null, "", "3.0 beta", "v3\n", "é", "a".repeat(129))) {
            assertEquals("$RECEIPT$PRODUCT_VERSION_FIELD", receipt(base, name))
        }
    }

    @Test
    fun rejectsChangedSourceEvenWithTheSameBytes() {
        val base = files.newFile("base.apk").apply { writeText("abc") }
        val replacement = files.newFile("replacement.apk").also { base.copyTo(it, overwrite = true) }
        val apk = InstalledPrimaryApk(replacement.path, "3.0", hasSplitApks = false)
        val failure = assertThrows(BootstrapFailure::class.java) {
            apk.deploymentReceipt(InstalledPrimary(10, base.path), 123, EXPECTED_SHA256)
        }
        assertTrue(failure.message.orEmpty().contains("source directory changed"))
    }

    @Test
    fun rejectsDifferentBytesWithTheExpectedVersionCode() {
        val base = files.newFile("base.apk").apply { writeText("differs from staged bytes") }
        val failure = assertThrows(BootstrapFailure::class.java) { receipt(base, "3.0") }
        assertTrue(failure.message.orEmpty().contains("does not match the staged APK"))
    }

    @Test
    fun rejectsSplitsEvenWhenTheBaseBytesMatch() {
        val base = files.newFile("base.apk").apply { writeText("abc") }
        val failure = assertThrows(BootstrapFailure::class.java) {
            val apk = InstalledPrimaryApk(base.path, "3.0", hasSplitApks = true)
            apk.deploymentReceipt(InstalledPrimary(10, base.path), 123, EXPECTED_SHA256)
        }
        assertTrue(failure.message.orEmpty().contains("single base APK"))
    }

    @Test
    fun rejectsUnreadableSource() {
        val missing = File(files.root, "base.apk")
        val failure = assertThrows(BootstrapFailure::class.java) { receipt(missing, "3.0") }
        assertTrue(failure.cause is IOException)
    }

    private fun receipt(base: File, name: String?): String =
        InstalledPrimaryApk(base.path, name, hasSplitApks = false)
            .deploymentReceipt(InstalledPrimary(10, base.path), 123, EXPECTED_SHA256)

    private companion object {
        const val EXPECTED_SHA256 = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        const val RECEIPT = "tekit-adb: primary-ready user=10 versionCode=123 sha256=$EXPECTED_SHA256"
        const val PRODUCT_VERSION_FIELD = " productVersion=${BuildConfig.PRODUCT_VERSION}"
    }
}
