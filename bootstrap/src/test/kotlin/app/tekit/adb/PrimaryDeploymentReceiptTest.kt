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
        for (argument in listOf("", "   ", other.path)) {
            assertThrows(BootstrapFailure::class.java) { BootstrapMain.resolveApkPath(argument, base.path) }
        }
        for (path in listOf(null, "", base.path + File.pathSeparator + other.path)) {
            assertThrows(BootstrapFailure::class.java) { BootstrapMain.resolveApkPath(base.path, path) }
        }
    }

    @Test
    fun reportsTheInstalledDigestAndBothVersions() {
        val base = files.newFile("base.apk").apply { writeText("abc") }
        assertEquals(
            "tekit-adb: primary-ready user=10 versionCode=110 sha256=$EXPECTED_SHA256 " +
                "versionName=tekit productVersion=${BuildConfig.PRODUCT_VERSION}",
            receipt(base),
        )
    }

    @Test
    fun rejectsChangedSourceEvenWithTheSameBytes() {
        val base = files.newFile("base.apk").apply { writeText("abc") }
        val replacement = files.newFile("replacement.apk").also { base.copyTo(it, overwrite = true) }
        val apk = InstalledPrimaryApk(replacement.path, hasSplitApks = false)
        val failure = assertThrows(BootstrapFailure::class.java) {
            receipt(base, apk)
        }
        assertTrue(failure.message.orEmpty().contains("source directory changed"))
    }

    @Test
    fun rejectsReplacementDuringGrantAndProfileChecks() {
        val base = files.newFile("base.apk").apply { writeText("abc") }
        val replacement = files.newFile("replacement.apk").also { base.copyTo(it, overwrite = true) }
        var installed = InstalledPrimaryApk(base.path, hasSplitApks = false)

        val failure = assertThrows(BootstrapFailure::class.java) {
            primaryDeploymentReceipt(InstalledPrimary(10, base.path), EXPECTED_SHA256, { installed }) {
                installed = InstalledPrimaryApk(replacement.path, hasSplitApks = false)
            }
        }
        assertTrue(failure.message.orEmpty().contains("installed APK changed during deployment verification"))
    }

    @Test
    fun rejectsBytesChangedAfterTheInstallCheck() {
        val base = files.newFile("base.apk").apply { writeText("abc") }
        val installed = InstalledPrimaryApk(base.path, hasSplitApks = false)
        assertEquals(EXPECTED_SHA256, installed.requireMatchingStagedApk(10, EXPECTED_SHA256))

        base.writeText("differs from staged bytes")
        val failure = assertThrows(BootstrapFailure::class.java) { receipt(base) }
        assertTrue(failure.message.orEmpty().contains("does not match the staged APK"))
    }

    @Test
    fun rejectsSplitsEvenWhenTheBaseBytesMatch() {
        val base = files.newFile("base.apk").apply { writeText("abc") }
        val failure = assertThrows(BootstrapFailure::class.java) {
            val apk = InstalledPrimaryApk(base.path, hasSplitApks = true)
            receipt(base, apk)
        }
        assertTrue(failure.message.orEmpty().contains("single base APK"))
    }

    @Test
    fun rejectsUnreadableSource() {
        val missing = File(files.root, "base.apk")
        val failure = assertThrows(BootstrapFailure::class.java) { receipt(missing) }
        assertTrue(failure.cause is IOException)
    }

    private fun receipt(
        base: File,
        installed: InstalledPrimaryApk = InstalledPrimaryApk(base.path, hasSplitApks = false),
    ): String = primaryDeploymentReceipt(InstalledPrimary(10, base.path), EXPECTED_SHA256, { installed }) {}

    private companion object {
        const val EXPECTED_SHA256 = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    }
}
